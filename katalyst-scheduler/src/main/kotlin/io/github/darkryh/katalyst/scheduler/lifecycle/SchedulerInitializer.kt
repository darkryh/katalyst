package io.github.darkryh.katalyst.scheduler.lifecycle

import io.github.darkryh.katalyst.core.component.Service
import io.github.darkryh.katalyst.core.di.KatalystContainerProvider
import io.github.darkryh.katalyst.core.startup.StartupPhaseTimer
import io.github.darkryh.katalyst.di.aot.AotMethodSites
import io.github.darkryh.katalyst.di.aot.AotPlanAccess
import io.github.darkryh.katalyst.di.invocation.CallableInvoker
import io.github.darkryh.katalyst.di.invocation.ParameterResolver
import io.github.darkryh.katalyst.di.internal.ServiceRegistry
import io.github.darkryh.katalyst.di.lifecycle.ReadyHook
import io.github.darkryh.katalyst.scheduler.exception.SchedulerInvocationException
import io.github.darkryh.katalyst.scheduler.job.SchedulerJobHandle
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import io.github.darkryh.katalyst.discovery.model.SchedulerBytecode
import io.github.darkryh.katalyst.discovery.model.SchedulerSection
import org.objectweb.asm.Type
import org.slf4j.LoggerFactory
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.TypeVariable
import java.lang.reflect.Type as JavaType
import java.lang.reflect.ParameterizedType
import java.lang.reflect.WildcardType
import kotlin.reflect.KFunction
import kotlin.reflect.KParameter
import kotlin.reflect.KVisibility
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.reflect.full.callSuspendBy
import kotlin.reflect.full.functions
import kotlin.reflect.jvm.isAccessible
import kotlin.reflect.jvm.javaMethod
import kotlin.reflect.jvm.jvmErasure

/**
 * A scheduler method found for a service: either by reflection ([SchedulerMethodCandidate]) or read from the boot
 * plan ([PlannedCandidate]). Everything after discovery (ordering, rejections, the summary) works on this view.
 */
private interface Candidate {
    val service: Service
    val methodName: String
    val sortKey: String
    val signature: String
}

private data class SchedulerMethodCandidate(
    override val service: Service,
    val method: KFunction<*>,
) : Candidate {
    override val methodName: String get() = method.name
    override val sortKey: String get() = service::class.qualifiedName ?: service::class.simpleName ?: ""
    override val signature: String get() = "${service::class.simpleName}.${method.name}()"
}

/** A candidate whose reflection and bytecode work was done when the application was built. */
private class PlannedCandidate(
    override val service: Service,
    val record: SchedulerSection.SchedulerMethod,
    private val owner: SchedulerSection.SchedulerService,
) : Candidate {
    override val methodName: String get() = record.name
    override val sortKey: String get() = owner.sortKey
    override val signature: String get() = "${owner.simpleName}.${record.name}()"
}

/**
 * A candidate the framework decided not to register, with the reason it was dropped.
 *
 * Rejections are reported at WARN and counted in the completion summary: losing a job must never
 * be silent, but it must not stop the application from booting either.
 */
private data class SchedulerMethodRejection(
    val candidate: Candidate,
    val reason: String,
)

/** The scheduler section of the boot plan, with the services it covers. */
private class PlannedScheduler(val services: Map<String, SchedulerSection.SchedulerService>, val sites: AotMethodSites?)

/**
 * Discovers scheduler registration methods declared on Katalyst services.
 *
 * The application-facing contract is:
 * - the owning class implements [Service]
 * - the scheduler method is public (private methods are skipped, and reported)
 * - the scheduler method returns [SchedulerJobHandle]
 * - the method schedules through `requireScheduler()`, either directly or through a helper on
 *   the same class hierarchy (see [SchedulerMethodBytecodeValidator])
 *
 * The method may be declared on a base class, and it may suspend: both are invoked normally.
 */
internal class SchedulerInitializer : ReadyHook {
    private val logger = LoggerFactory.getLogger("SchedulerInitializer")

    override val id: String = "SchedulerInitializer"
    override val order: Int = -50

    /**
     * Methods reached while proving an accepted candidate registers jobs.
     *
     * A private helper in this set is not a dropped scheduler method - it is the delegate of one -
     * so it must not be reported as a rejection.
     */
    private val delegationTargets = mutableSetOf<SchedulerBytecode.MethodRef>()

    /** Class files parsed during this run, so each is read once however many methods share it. */
    private var bytecodeCache = SchedulerMethodBytecodeValidator.ClassFileCache()

    override suspend fun onReady() {
        try {
            val allServices = ServiceRegistry.getAll()
            logger.info("Scheduler runtime-ready initialization started")
            logger.debug("Scheduler scanning {} service instance(s)", allServices.size)

            if (allServices.isEmpty()) {
                logger.info("Scheduler initialization completed: no services available for scanning")
                return
            }

            delegationTargets.clear()
            lastScan = null
            bytecodeCache = SchedulerMethodBytecodeValidator.ClassFileCache()
            val discoveryStart = System.nanoTime()
            // Services whose class the boot plan covers need no reflection or bytecode reading: the build did it.
            // Anything else (no plan, or a class outside it) goes through the dynamic path below, unchanged.
            val plan = plannedScheduler()
            val planned = plan?.let { allServices.filter { service -> service.javaClass.name in it.services } }.orEmpty()
            val dynamicServices = if (plan == null) allServices else allServices.filter { it !in planned }
            if (plan != null) {
                logger.debug("Scheduler discovery: {} service(s) from the boot plan, {} dynamic", planned.size, dynamicServices.size)
            }
            val plannedCandidates = planned.flatMap { service ->
                val owner = plan!!.services.getValue(service.javaClass.name)
                owner.methods.map { PlannedCandidate(service, it, owner) }
            }
            val dynamicCandidates = discoverCandidateMethods(dynamicServices)
            val validatedDynamic = validateCandidatesByBytecode(dynamicCandidates)
            plannedCandidates.filter { !it.record.isPrivate && it.record.accepted }.forEach {
                delegationTargets += it.record.visited
            }
            val candidates: List<Candidate> = (dynamicCandidates + plannedCandidates.filter { !it.record.isPrivate }).ordered()
            val validatedMethods: List<Candidate> = (validatedDynamic +
                plannedCandidates.filter { !it.record.isPrivate && it.record.accepted }).ordered()
            val rejections = collectRejections(dynamicServices, dynamicCandidates, validatedDynamic, candidates, validatedMethods,
                plannedCandidates.filter { it.record.isPrivate })
            StartupPhaseTimer.record(
                StartupPhaseTimer.SCHEDULER_DISCOVERY,
                System.nanoTime() - discoveryStart,
                candidates.size,
            )

            rejections.forEach { rejection ->
                // A rejection is never fatal - the application keeps booting - but losing a job
                // has to be visible, so it is reported here and counted in the summary below.
                logger.warn(
                    "Scheduler service method not registered: {} {}",
                    rejection.candidate.signature,
                    rejection.reason,
                )
            }

            if (validatedMethods.isEmpty()) {
                logger.debug("No scheduler service method survived discovery and validation")
                logCompletion(registrations = 0, rejections = rejections.size, failures = 0)
                return
            }

            val container = KatalystContainerProvider.currentOrNull()
            val resolver = container?.let(::ParameterResolver)
            var successCount = 0
            var failureCount = 0
            val failureDetails = mutableListOf<String>()

            validatedMethods.forEach { candidate ->
                val signature = candidate.signature

                try {
                    logger.debug("Invoking scheduler service method {}", signature)
                    val result = invokeCandidate(candidate, plan, container, resolver, signature)

                    if (result is SchedulerJobHandle) {
                        logger.debug("Scheduler service method registered successfully: {}", signature)
                        successCount++
                    } else {
                        val reason = "$signature returned ${result?.let { it::class.simpleName } ?: "null"} " +
                            "instead of SchedulerJobHandle"
                        logger.error(
                            "Scheduler service method returned invalid type: {} -> {}",
                            signature,
                            result?.let { it::class.simpleName } ?: "null",
                        )
                        failureCount++
                        failureDetails += reason
                    }
                } catch (e: Exception) {
                    // Isolate this candidate's failure: log it and keep registering the rest.
                    // The aggregate failure is surfaced once, after all candidates are attempted, below.
                    // `message` is null for plenty of exception types, so fall back to toString():
                    // an aggregate that reads "...: null" tells the application nothing.
                    val cause = e.message ?: e.toString()
                    logger.error("Scheduler service method failed: {} - {}", signature, cause)
                    failureCount++
                    failureDetails += "$signature: $cause"
                }
            }

            logCompletion(
                registrations = successCount,
                rejections = rejections.size,
                failures = failureCount,
            )

            if (failureCount > 0) {
                throw SchedulerInvocationException(
                    message = "Scheduler invocation encountered $failureCount error(s): " +
                        failureDetails.joinToString("; "),
                )
            }
        } catch (e: Exception) {
            logger.error("Scheduler runtime-ready initialization failed: {}", e.message ?: e.toString())
            throw e
        } finally {
            // Boot-scoped: never keep services or class-file facts alive past this run.
            lastScan = null
            bytecodeCache = SchedulerMethodBytecodeValidator.ClassFileCache()
        }
    }

    /**
     * Invokes one scheduler method, resolving its parameters from the container.
     *
     * Suspend methods take a separate path: [KFunction.callBy] cannot invoke one (it has no
     * continuation to pass) and fails with an exception that carries no useful message. [onReady]
     * is itself suspending, so the arguments are resolved through the same [ParameterResolver]
     * [CallableInvoker] would use and the call is completed with `callSuspendBy` from here.
     */
    private suspend fun invokeSchedulerMethod(
        service: Service,
        method: KFunction<*>,
        resolver: ParameterResolver?,
        signature: String,
    ): Any? {
        val ownerDescription = "scheduler method $signature"

        if (!method.isSuspend) {
            return CallableInvoker.callMemberWithDefaults(
                instance = service,
                function = method,
                resolver = resolver,
                ownerDescription = ownerDescription,
            )
        }

        method.isAccessible = true
        val instanceParameter = method.parameters
            .firstOrNull { it.kind == KParameter.Kind.INSTANCE }
            ?: throw IllegalArgumentException("Cannot invoke ${method.name}: missing instance parameter")

        val supplied = mapOf<KParameter, Any?>(instanceParameter to service)
        val arguments = resolver?.resolveParameters(
            function = method,
            suppliedParameters = supplied,
            ownerDescription = ownerDescription,
        ) ?: supplied

        return try {
            method.callSuspendBy(arguments)
        } catch (error: InvocationTargetException) {
            throw error.targetException ?: error
        }
    }

    private fun discoverCandidateMethods(services: List<Service>): List<SchedulerMethodCandidate> =
        scan(services).publicCandidates

    /**
     * The result of walking [services] once: every function that registers scheduler jobs, split
     * into the public candidates and the private ones reported as rejections.
     */
    private class ServiceScan(
        val services: List<Service>,
        val publicCandidates: List<SchedulerMethodCandidate>,
        val privateCandidates: List<SchedulerMethodCandidate>,
    )

    private var lastScan: ServiceScan? = null

    private fun scan(services: List<Service>): ServiceScan {
        lastScan?.takeIf { it.services === services }?.let { return it }

        val publicCandidates = mutableListOf<SchedulerMethodCandidate>()
        val privateCandidates = mutableListOf<SchedulerMethodCandidate>()

        services.forEach { service ->
            // Java-reflection pre-filter: a class whose hierarchy has no method that could
            // register jobs (returns a SchedulerJobHandle, or suspends) skips kotlin-reflect.
            if (!SchedulerCandidateSignatures.mayHaveCandidates(service.javaClass)) return@forEach

            // `functions` includes inherited members, so a scheduler method declared on a base
            // service class is a candidate too. It runs once per service for both lists.
            service::class.functions
                .filter { function -> function.registersSchedulerJobs() }
                .forEach { function ->
                    val candidate = SchedulerMethodCandidate(service, function)
                    if (function.visibility == KVisibility.PRIVATE) {
                        privateCandidates += candidate
                    } else {
                        publicCandidates += candidate
                    }
                }
        }

        return ServiceScan(services, publicCandidates.sorted(), privateCandidates.sorted()).also { lastScan = it }
    }

    private fun validateCandidatesByBytecode(
        candidates: List<SchedulerMethodCandidate>,
    ): List<SchedulerMethodCandidate> =
        candidates.filter { candidate ->
            // Resolve the JVM method from the KFunction: looking it up by name on the concrete
            // class drops methods inherited from a base class and can pick the wrong overload.
            val javaMethod = candidate.method.javaMethod ?: return@filter false

            val outcome = SchedulerMethodBytecodeValidator.validate(
                method = javaMethod,
                serviceClass = candidate.service::class.java,
                cache = bytecodeCache,
            )
            if (outcome.valid) {
                delegationTargets += outcome.visited
            }

            logger.debug(
                "Method {}.{} bytecode validation: {}",
                candidate.service::class.simpleName,
                candidate.method.name,
                outcome.valid,
            )
            outcome.valid
        }

    /**
     * Collects every candidate the framework decided not to register, with a concrete reason.
     *
     * Private helpers that an accepted method delegates to are deliberately not rejections: they
     * are how that method registers its jobs.
     */
    private fun collectRejections(
        dynamicServices: List<Service>,
        dynamicCandidates: List<SchedulerMethodCandidate>,
        validatedDynamic: List<SchedulerMethodCandidate>,
        candidates: List<Candidate>,
        validated: List<Candidate>,
        plannedPrivate: List<PlannedCandidate>,
    ): List<SchedulerMethodRejection> {
        val rejections = mutableListOf<SchedulerMethodRejection>()

        // Each candidate exists once per run, so identity is the exact comparison (a service that implements
        // equals() must not make one instance's accepted method hide another instance's rejected one).
        val accepted = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Candidate, Boolean>())
        accepted.addAll(validated)

        candidates.filterNot { it in accepted }.forEach { candidate ->
            val resolved = when (candidate) {
                is SchedulerMethodCandidate -> candidate.method.javaMethod != null
                is PlannedCandidate -> candidate.record.ref != null
                else -> true
            }
            val reason = if (!resolved) {
                "cannot be resolved to a JVM method"
            } else {
                "does not reach ServiceScheduler.jobs within " +
                    "${SchedulerBytecode.MAX_DELEGATION_DEPTH} calls"
            }
            rejections += SchedulerMethodRejection(candidate, reason)
        }

        val privateCandidates: List<Candidate> = (discoverPrivateCandidates(dynamicServices) + plannedPrivate).ordered()
        rejections += privateCandidates
            .filterNot { candidate -> candidate.isDelegationTarget() }
            .map { candidate ->
                SchedulerMethodRejection(candidate, "is private (scheduler methods must be public)")
            }

        return rejections.sortedBy { it.candidate.signature }
    }

    private fun discoverPrivateCandidates(services: List<Service>): List<SchedulerMethodCandidate> =
        scan(services).privateCandidates

    private fun Candidate.isDelegationTarget(): Boolean = when (this) {
        is SchedulerMethodCandidate -> method.javaMethod?.let { SchedulerMethodBytecodeValidator.refOf(it) in delegationTargets } ?: false
        is PlannedCandidate -> record.ref != null && record.ref in delegationTargets
        else -> false
    }

    private fun logCompletion(registrations: Int, rejections: Int, failures: Int) {
        logger.info(
            "Scheduler initialization completed: {} registration(s), {} rejection(s), {} failure(s)",
            registrations,
            rejections,
            failures,
        )
    }

    private fun KFunction<*>.registersSchedulerJobs(): Boolean =
        SchedulerJobHandle::class.java.isAssignableFrom(returnType.jvmErasure.java)

    private fun List<SchedulerMethodCandidate>.sorted(): List<SchedulerMethodCandidate> =
        sortedWith(compareBy<SchedulerMethodCandidate>({ it.sortKey }, { it.methodName }))

    /** The stable global order every consumer sees: owning class, then method name. */
    private fun <T : Candidate> List<T>.ordered(): List<T> =
        sortedWith(compareBy<T>({ it.sortKey }, { it.methodName }))

    /** The boot plan's scheduler section, or null when this boot did not select a plan (or the section cannot be read). */
    private fun plannedScheduler(): PlannedScheduler? {
        val bytes = AotPlanAccess.section(SchedulerSection.ID) ?: return null
        return try {
            val section = SchedulerSection.decode(bytes)
            val sites = section.sitesClass?.let { AotPlanAccess.generated(it, AotMethodSites::class.java) }
            PlannedScheduler(section.services.associateBy { it.type }, sites)
        } catch (error: Exception) {
            logger.warn("Scheduler plan section is unusable ({}); discovering scheduler methods at runtime", error.message)
            null
        }
    }

    private suspend fun invokeCandidate(
        candidate: Candidate,
        plan: PlannedScheduler?,
        container: io.github.darkryh.katalyst.core.di.KatalystContainer?,
        resolver: ParameterResolver?,
        signature: String,
    ): Any? = when (candidate) {
        is SchedulerMethodCandidate -> invokeSchedulerMethod(candidate.service, candidate.method, resolver, signature)
        is PlannedCandidate -> {
            val sites = plan?.sites
            if (candidate.record.site != PlanFormat.NO_CALL_SITE && sites != null && container != null) {
                // Direct call generated at build time: same parameter resolution, no kotlin-reflect.
                suspendCoroutineUninterceptedOrReturn<Any?> { continuation ->
                    sites.invoke(candidate.record.site, candidate.service, container, continuation)
                }
            } else {
                invokeSchedulerMethod(candidate.service, reflectedFunction(candidate), resolver, signature)
            }
        }
        else -> error("unknown scheduler candidate ${candidate::class}")
    }

    /** The KFunction behind a planned candidate that has no direct call site (found by its JVM identity). */
    private fun reflectedFunction(candidate: PlannedCandidate): KFunction<*> {
        val ref = candidate.record.ref
        return candidate.service::class.functions.firstOrNull { function ->
            function.name == candidate.record.name &&
                function.javaMethod?.let(SchedulerMethodBytecodeValidator::refOf) == ref
        } ?: throw IllegalStateException("Scheduler method ${candidate.signature} is not part of ${candidate.service.javaClass.name}")
    }
}

/**
 * Cheap JVM-signature pre-filter for scheduler discovery.
 *
 * A function can only register scheduler jobs if its Kotlin return type erases to a
 * [SchedulerJobHandle], so some method in the class, its superclasses or its interfaces must
 * either return a [SchedulerJobHandle] (or subtype) on the JVM, or be a `suspend` function whose
 * continuation's generic signature (the only place its result type survives) does not rule it out. Methods with a
 * mangled name (a value class is involved) are kept too. A class with none of those can be skipped
 * without ever asking kotlin-reflect for its `functions`; any class with a possible match is
 * resolved through `functions` unchanged, which keeps overrides, bridges, default-argument
 * synthetics and visibility exactly as before.
 */
internal object SchedulerCandidateSignatures {
    private val cache = object : ClassValue<Boolean>() {
        override fun computeValue(type: Class<*>): Boolean = scan(type)
    }

    fun mayHaveCandidates(type: Class<*>): Boolean = cache.get(type)

    private fun scan(root: Class<*>): Boolean {
        val visited = HashSet<Class<*>>()
        val pending = ArrayDeque<Class<*>>()
        pending.add(root)
        while (pending.isNotEmpty()) {
            val current = pending.removeLast()
            if (current == Any::class.java || !visited.add(current)) continue
            val methods = try {
                current.declaredMethods
            } catch (_: Throwable) {
                // Cannot be introspected: cannot be ruled out.
                return true
            }
            if (methods.any(::couldRegisterJobs)) return true
            current.superclass?.let(pending::add)
            current.interfaces.forEach(pending::add)
        }
        return false
    }

    private fun couldRegisterJobs(method: Method): Boolean {
        // Compiler-generated members (`$default`, `access$...`, bridges) are not Kotlin functions
        // and never appear in `functions`.
        if (method.isSynthetic || method.isBridge) return false
        if (SchedulerJobHandle::class.java.isAssignableFrom(method.returnType)) return true
        if (method.name.contains('-')) return true
        val parameters = method.parameterTypes
        if (parameters.isEmpty() || parameters.last() != kotlin.coroutines.Continuation::class.java) return false
        return suspendResultMayBeJobHandle(method)
    }

    /**
     * A suspend function erases its result to `Object`, but kotlinc keeps it in the generic
     * signature of the trailing continuation (`Continuation<? super R>`). Only a result that is
     * provably not a [SchedulerJobHandle] is ruled out; anything unusual stays a candidate.
     */
    private fun suspendResultMayBeJobHandle(method: Method): Boolean = try {
        val continuation = method.genericParameterTypes.last() as? ParameterizedType ?: return true
        val argument = continuation.actualTypeArguments.singleOrNull() as? WildcardType ?: return true
        val lower = argument.lowerBounds.singleOrNull() ?: return true
        erasureMayBeJobHandle(lower)
    } catch (_: Throwable) {
        true
    }

    private fun erasureMayBeJobHandle(type: JavaType): Boolean = when (type) {
        is Class<*> -> SchedulerJobHandle::class.java.isAssignableFrom(type)
        is ParameterizedType -> erasureMayBeJobHandle(type.rawType)
        // jvmErasure of a type variable is the erasure of its first bound.
        is TypeVariable<*> -> erasureMayBeJobHandle(type.bounds.first())
        else -> true
    }
}

/**
 * Decides whether a candidate method really registers scheduler jobs, by reading its bytecode.
 *
 * A method qualifies when it invokes one of the scheduler DSL entry points on `SchedulerService`
 * or `ServiceScheduler`. That call does not have to be in the method's own body: registration is
 * frequently delegated to a helper, so calls to other methods **of the same class hierarchy** are
 * followed too, up to [SchedulerBytecode.MAX_DELEGATION_DEPTH] hops. Every `(owner, name, descriptor)` triple is
 * recorded as it is visited, which both memoises the walk and makes a cycle (`a -> b -> a`)
 * terminate instead of recursing forever.
 *
 * The proof itself is [SchedulerBytecode], shared with the build-side scheduler contributor so the boot plan and this
 * dynamic path (used for classes a plan does not cover) cannot disagree. This object only supplies class files from
 * the live class loader.
 */
internal object SchedulerMethodBytecodeValidator {
    private val logger = LoggerFactory.getLogger("SchedulerMethodBytecodeValidator")

    internal data class Outcome(
        val valid: Boolean,
        val visited: Set<SchedulerBytecode.MethodRef>,
    )

    fun refOf(method: Method): SchedulerBytecode.MethodRef = SchedulerBytecode.MethodRef(
        owner = Type.getInternalName(method.declaringClass),
        name = method.name,
        descriptor = Type.getMethodDescriptor(method),
    )

    /**
     * Parses each class file once. Create one per discovery run and discard it: it holds nothing
     * that outlives the run, so no classloader is pinned.
     */
    internal class ClassFileCache {
        private val facts = HashMap<Pair<ClassLoader, String>, SchedulerBytecode.ClassFacts?>()

        fun factsOf(loader: ClassLoader, owner: String, parse: () -> SchedulerBytecode.ClassFacts?): SchedulerBytecode.ClassFacts? {
            val key = loader to owner
            if (facts.containsKey(key)) return facts[key]
            return parse().also { facts[key] = it }
        }
    }

    fun validate(method: Method, serviceClass: Class<*>, cache: ClassFileCache = ClassFileCache()): Outcome =
        runCatching {
            val loader = serviceClass.classLoader
                ?: method.declaringClass.classLoader
                ?: Thread.currentThread().contextClassLoader
                ?: return@runCatching Outcome(valid = false, visited = emptySet())

            // The concrete service and the declaring class can differ (inherited methods), and
            // both ends of that chain are legitimate delegation targets.
            val hierarchy = hierarchyOf(serviceClass) + hierarchyOf(method.declaringClass)
            val outcome = SchedulerBytecode.validate(refOf(method), hierarchy) { owner ->
                cache.factsOf(loader, owner) { parseClassFacts(loader, owner) }
            }
            Outcome(valid = outcome.valid, visited = outcome.visited)
        }.getOrElse { error ->
            logger.debug("Bytecode validation failed for {}: {}", method.name, error.message)
            Outcome(valid = false, visited = emptySet())
        }

    private fun parseClassFacts(loader: ClassLoader, owner: String): SchedulerBytecode.ClassFacts? {
        val stream = loader.getResourceAsStream("$owner.class") ?: return null
        return stream.use { SchedulerBytecode.parse(it.readBytes()) }
    }

    /** Internal names of a class, its superclasses and every interface they implement. */
    private fun hierarchyOf(type: Class<*>): Set<String> {
        val names = linkedSetOf<String>()
        var current: Class<*>? = type

        while (current != null && current != Any::class.java) {
            names += Type.getInternalName(current)
            current.interfaces.forEach { collectInterfaces(it, names) }
            current = current.superclass
        }

        return names
    }

    private fun collectInterfaces(type: Class<*>, into: MutableSet<String>) {
        val internalName = Type.getInternalName(type)
        if (!into.add(internalName)) return
        // Kotlin compiles interface method bodies into a nested DefaultImpls class.
        into += "$internalName\$DefaultImpls"
        type.interfaces.forEach { collectInterfaces(it, into) }
    }
}
