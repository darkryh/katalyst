package io.github.darkryh.katalyst.scheduler.lifecycle

import io.github.darkryh.katalyst.core.component.Service
import io.github.darkryh.katalyst.core.di.KatalystContainer
import io.github.darkryh.katalyst.core.di.KatalystContainerProvider
import io.github.darkryh.katalyst.core.startup.StartupPhaseTimer
import io.github.darkryh.katalyst.di.aot.AotPlanAccess
import io.github.darkryh.katalyst.di.internal.ServiceRegistry
import io.github.darkryh.katalyst.di.lifecycle.ReadyHook
import io.github.darkryh.katalyst.scheduler.exception.SchedulerInvocationException
import io.github.darkryh.katalyst.scheduler.job.SchedulerJobHandle
import io.github.darkryh.katalyst.discovery.model.SchedulerBytecode
import io.github.darkryh.katalyst.discovery.model.SchedulerSection
import org.slf4j.LoggerFactory
import java.util.IdentityHashMap
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

/**
 * A scheduler method of a service, read from the boot plan: its reflection and bytecode work was done when the
 * application was built. Ordering, rejections and the summary work on this view.
 */
private class PlannedCandidate(
    val service: Service,
    val record: SchedulerSection.SchedulerMethod,
    private val owner: SchedulerSection.SchedulerService,
) {
    val methodName: String get() = record.name
    val jvmOrder: String get() = record.ref?.let { it.descriptor + it.owner.replace('/', '.') + it.name }.orEmpty()
    val sortKey: String get() = owner.sortKey
    val signature: String get() = "${owner.simpleName}.${record.name}()"
}

/**
 * A candidate the framework decided not to register, with the reason it was dropped.
 *
 * Rejections are reported at WARN and counted in the completion summary: losing a job must never
 * be silent, but it must not stop the application from booting either.
 */
private data class SchedulerMethodRejection(
    val candidate: PlannedCandidate,
    val reason: String,
)

/** The scheduler section of the boot plan, with the services it covers. */
private class PlannedScheduler(section: SchedulerSection, val sites: SchedulerMethodSites?) {
    val services = section.services.associateBy { it.type }
    private val additional = section.additionalCoverage.toHashSet()
    private val roots = section.coverageRoots

    fun covers(name: String): Boolean = name in additional || roots.any { name.startsWith("$it.") }
}

/**
 * Registers the scheduler methods the boot plan found on Katalyst services.
 *
 * The application-facing contract, checked when the application is built (see the scheduler's plan section):
 * - the owning class implements [Service]
 * - the scheduler method is public (private methods are skipped, and reported)
 * - the scheduler method returns [SchedulerJobHandle]
 * - the method schedules through `requireScheduler()`, either directly or through a helper on
 *   the same class hierarchy (bounded by [SchedulerBytecode.MAX_DELEGATION_DEPTH])
 *
 * The method may be declared on a base class, and it may suspend: both are invoked normally.
 * Registration runs in class order (qualified name, falling back to simple name), then in Kotlin
 * method-name order. Overloads of one name run in ascending JVM descriptor order, then declaring
 * class and JVM method-name order. Identical call sites retain the live service instance order.
 *
 * A service the plan does not cover (registered manually, outside the build's scan roots) contributes no
 * scheduler methods; it is reported, and its jobs must be registered with the `scheduler.jobs` DSL.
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

    override suspend fun onReady() {
        io.github.darkryh.katalyst.scheduler.telemetry.SchedulerTelemetry.recordDiscovery(0, emptyMap())
        try {
            val plan = plannedScheduler()
            val container = KatalystContainerProvider.currentOrNull()
            val allServices = ServiceRegistry.getAll().let { registered ->
                if (container == null) registered
                else {
                    val seen = IdentityHashMap<Service, Boolean>()
                    (registered + container.getAll(Service::class)).filter { seen.put(it, true) == null }
                }
            }
            logger.info("Scheduler runtime-ready initialization started")
            logger.debug("Scheduler scanning {} service instance(s)", allServices.size)

            if (allServices.isEmpty()) {
                logger.info("Scheduler initialization completed: no services available for scanning")
                return
            }

            delegationTargets.clear()
            val discoveryStart = System.nanoTime()
            val missing = allServices.map { it.javaClass.name }.distinct().filterNot(plan.services::containsKey).sorted()
            val covered = missing.filter(plan::covers)
            check(covered.isEmpty()) {
                "Scheduler plan has no service row for covered classes ${covered.joinToString()}. Rebuild the Katalyst plan."
            }
            if (missing.isNotEmpty()) {
                logger.warn("Scheduler plan does not cover manually registered services {}. " +
                    "Include their packages in build coverage or register their jobs explicitly with the scheduler.jobs DSL.",
                    missing.joinToString())
            }
            val planned = allServices.filter { it.javaClass.name in plan.services }
            val plannedCandidates = planned.flatMap { service ->
                val owner = plan.services.getValue(service.javaClass.name)
                owner.methods.map { PlannedCandidate(service, it, owner) }
            }
            plannedCandidates.filter { !it.record.isPrivate && it.record.accepted }.forEach {
                delegationTargets += it.record.visited
            }
            val candidates = plannedCandidates.filter { !it.record.isPrivate }.ordered()
            val validatedMethods = plannedCandidates.filter { !it.record.isPrivate && it.record.accepted }.ordered()
            val rejections = collectRejections(candidates, validatedMethods, plannedCandidates.filter { it.record.isPrivate })
            io.github.darkryh.katalyst.scheduler.telemetry.SchedulerTelemetry.recordDiscovery(
                validatedMethods.size + rejections.size,
                rejections.asSequence().take(512).associate { it.candidate.signature to it.reason },
            )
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

                        var successCount = 0
            var failureCount = 0
            val failureDetails = mutableListOf<String>()

            validatedMethods.forEach { candidate ->
                val signature = candidate.signature

                try {
                    logger.debug("Invoking scheduler service method {}", signature)
                    val result = invokeCandidate(candidate, plan, container, signature)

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
            // Boot-scoped: never keep services alive past this run.
            delegationTargets.clear()
        }
    }

    /**
     * Collects every candidate the framework decided not to register, with a concrete reason.
     *
     * Private helpers that an accepted method delegates to are deliberately not rejections: they
     * are how that method registers its jobs.
     */
    private fun collectRejections(
        candidates: List<PlannedCandidate>,
        validated: List<PlannedCandidate>,
        plannedPrivate: List<PlannedCandidate>,
    ): List<SchedulerMethodRejection> {
        val rejections = mutableListOf<SchedulerMethodRejection>()

        // Each candidate exists once per run, so identity is the exact comparison (a service that implements
        // equals() must not make one instance's accepted method hide another instance's rejected one).
        val accepted = java.util.Collections.newSetFromMap(IdentityHashMap<PlannedCandidate, Boolean>())
        accepted.addAll(validated)

        candidates.filterNot { it in accepted }.forEach { candidate ->
            val reason = if (candidate.record.ref == null) {
                "cannot be resolved to a JVM method"
            } else {
                "does not reach ServiceScheduler.jobs within " +
                    "${SchedulerBytecode.MAX_DELEGATION_DEPTH} calls"
            }
            rejections += SchedulerMethodRejection(candidate, reason)
        }

        rejections += plannedPrivate.ordered()
            .filterNot { candidate -> candidate.isDelegationTarget() }
            .map { candidate ->
                SchedulerMethodRejection(candidate, "is private (scheduler methods must be public)")
            }

        return rejections.sortedBy { it.candidate.signature }
    }

    private fun PlannedCandidate.isDelegationTarget(): Boolean = record.ref != null && record.ref in delegationTargets

    private fun logCompletion(registrations: Int, rejections: Int, failures: Int) {
        logger.info(
            "Scheduler initialization completed: {} registration(s), {} rejection(s), {} failure(s)",
            registrations,
            rejections,
            failures,
        )
    }

    private fun List<PlannedCandidate>.ordered(): List<PlannedCandidate> =
        sortedWith(compareBy<PlannedCandidate>({ it.sortKey }, { it.methodName }, { it.jvmOrder }))

    private fun plannedScheduler(): PlannedScheduler {
        val boot = checkNotNull(AotPlanAccess.current()) {
            "No Katalyst plan is active. Build the application with the Katalyst Gradle plugin."
        }
        val bytes = checkNotNull(boot.section(SchedulerSection.ID)) {
            "Enabled scheduler is missing its Katalyst plan section. Rebuild with the scheduler AOT companion."
        }
        return try {
            val section = SchedulerSection.decode(bytes)
            val sites = section.sitesClass?.let { boot.generated(it, SchedulerMethodSites::class.java) }
            val count = section.services.sumOf { service -> service.methods.count { it.accepted } }
            check((sites?.siteCount ?: 0) == count) { "generated dispatch range does not match the scheduler section" }
            PlannedScheduler(section, sites)
        } catch (error: Exception) {
            throw IllegalStateException("Invalid Katalyst scheduler plan section. Rebuild the Katalyst plan. ${error.message}", error)
        } catch (error: LinkageError) {
            throw IllegalStateException("Cannot link the Katalyst scheduler dispatch. Rebuild the Katalyst plan.", error)
        }
    }

    private suspend fun invokeCandidate(
        candidate: PlannedCandidate,
        plan: PlannedScheduler,
        container: KatalystContainer?,
        signature: String,
    ): Any? {
        val sites = checkNotNull(plan.sites) { "Scheduler plan has no dispatch for $signature" }
        val activeContainer = checkNotNull(container) { "No active container for $signature" }
        return suspendCoroutineUninterceptedOrReturn<Any?> { continuation ->
            sites.invoke(candidate.record.site, candidate.service, activeContainer, continuation)
        }
    }
}
