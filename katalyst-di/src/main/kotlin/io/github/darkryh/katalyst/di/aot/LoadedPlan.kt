package io.github.darkryh.katalyst.di.aot

import io.github.darkryh.katalyst.core.di.KatalystContainer
import io.github.darkryh.katalyst.core.startup.StartupPhaseTimer
import io.github.darkryh.katalyst.di.analysis.ComponentNode
import io.github.darkryh.katalyst.di.analysis.Dependency
import io.github.darkryh.katalyst.di.analysis.DependencyGraph
import io.github.darkryh.katalyst.di.analysis.DependencySource
import io.github.darkryh.katalyst.di.analysis.KnownPlatformTypes
import io.github.darkryh.katalyst.di.exception.FatalDependencyValidationException
import io.github.darkryh.katalyst.di.validation.DependencyValidator
import io.github.darkryh.katalyst.discovery.model.ArchiveSeal
import io.github.darkryh.katalyst.discovery.model.ClasspathSeal
import io.github.darkryh.katalyst.discovery.model.DiscoveryRules
import io.github.darkryh.katalyst.discovery.model.PlanComponent
import io.github.darkryh.katalyst.discovery.model.PlanData
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import io.github.darkryh.katalyst.discovery.model.PlanRelink
import io.github.darkryh.katalyst.discovery.model.ViewIndex
import io.github.darkryh.katalyst.discovery.model.PlanRoute
import org.objectweb.asm.Type
import org.slf4j.LoggerFactory
import java.io.DataInputStream
import java.io.File
import java.net.JarURLConnection
import kotlin.reflect.KClass

internal class LoadedPlan(val data: PlanData, val loader: ClassLoader) {
    val components = data.components.associateBy { it.name }

    /**
     * Loads (never initializes) every class the plan will touch on a daemon thread, while the main thread is
     * still opening the database and building features. Loading has no observable effect beyond making the
     * later `Class.forName` calls cheap; a class that cannot be loaded is left for the main thread to report
     * exactly as before.
     */
    fun prefetchClasses() {
        val names = LinkedHashSet<String>()
        for (component in data.components) {
            names += component.name
            component.dependencies.mapTo(names) { it.type }
        }
        names += data.configs
        names += data.tables
        data.routes.mapTo(names) { it.owner }
        Thread({
            for (name in names) {
                try {
                    Class.forName(name, false, loader)
                } catch (_: Throwable) {
                    // Reported by the main thread when (and if) the class is actually needed.
                }
            }
        }, "katalyst-aot-prefetch").apply { isDaemon = true }.start()
    }

    fun type(name: String): KClass<*> = Class.forName(name, false, loader).kotlin

    /** The generated call-site table, defined once on first use. */
    private val callSites: AotCallSites by lazy(LazyThreadSafetyMode.NONE) {
        Class.forName(PlanFormat.CALL_SITES, true, loader).asSubclass(AotCallSites::class.java)
            .getDeclaredConstructor().newInstance()
    }

    /** The generated config binders, or null when no configuration type qualified for a generated binder. */
    val configBinders: AotConfigBinders? by lazy(LazyThreadSafetyMode.NONE) {
        if (data.configBinders.all { it == PlanFormat.NO_CALL_SITE }) null
        else Class.forName(PlanFormat.CONFIG_BINDERS, true, loader).asSubclass(AotConfigBinders::class.java)
            .getDeclaredConstructor().newInstance()
    }

    fun newInstance(component: PlanComponent, container: KatalystContainer): Any? =
        if (component.factory == PlanFormat.NO_CALL_SITE) null else callSites.create(component.factory, container)

    fun routeInstaller(route: PlanRoute): ((Any) -> Unit)? =
        route.installer.takeIf { it != PlanFormat.NO_CALL_SITE }?.let { index -> { receiver -> callSites.install(index, receiver) } }

    fun routeMethod(route: PlanRoute): java.lang.reflect.Method {
        val methods = type(route.owner).java.declaredMethods
        return methods.single { it.name == route.name && Type.getMethodDescriptor(it) == route.descriptor }
    }

    /**
     * Analyzer availability is by type, even for qualified parameters. Preserve its probes of
     * live bindings before the first bean is instantiated (a probe can materialize a lazy bean).
     */
    fun preflight(container: KatalystContainer, additionalTypes: Set<KClass<*>>) {
        val known = KnownPlatformTypes.alwaysAvailableContracts +
            KnownPlatformTypes.loadOptionalFeatureContracts(logger) + additionalTypes
        val prebound = known.mapTo(hashSetOf()) { it.java.name } + data.configs
        val failures = linkedMapOf<String, MutableList<Dependency>>()
        val transactionManager = KnownPlatformTypes.persistenceContracts.single {
            it.java.name.endsWith(".DatabaseTransactionManager")
        }
        // Each distinct dependency type is loaded and probed once, in first-use order. A probe is idempotent
        // (it either finds the binding or does not) and a throwing probe is the expensive case.
        val types = HashMap<String, KClass<*>>()
        val skipped = HashSet<String>()
        val availability = HashMap<String, Boolean>()
        for (component in data.components) {
            for (dependency in component.dependencies) {
                if (dependency.type in prebound || dependency.type in skipped) continue
                val type = types.getOrPut(dependency.type) { type(dependency.type) }
                if (type in known) {
                    skipped += dependency.type
                    continue
                }
                val available = availability.getOrPut(dependency.type) {
                    try {
                        container.contains(type)
                    } catch (e: Exception) {
                        logger.debug("Type {} not directly available in container: {}", type.simpleName, e.message)
                        false
                    }
                }
                if ((!available && dependency.open && !dependency.optional && component.graph) ||
                    (type == transactionManager && dependency.open)
                ) {
                    val source = if (dependency.property) DependencySource.WELL_KNOWN_PROPERTY else DependencySource.CONSTRUCTOR
                    failures.getOrPut(component.name, ::mutableListOf) += Dependency(
                        type, dependency.name ?: "param", dependency.optional, available, source,
                        qualifierName = dependency.qualifier,
                    )
                }
            }
        }
        if (failures.isEmpty() && data.components.all { it.instantiable }) return

        val nodes = data.components.associate { component ->
            val type = type(component.name)
            type to ComponentNode(type, failures[component.name].orEmpty(), emptyList(), true, component.instantiable)
        }
        val graph = DependencyGraph(nodes, emptyMap(), emptyMap(), known + data.configs.map(::type))
        val validator = DependencyValidator(graph)
        val errors = validator.findMissingDependencies() + validator.findUninstantiableTypes() +
            validator.validateWellKnownProperties() + validator.validateSecondaryTypeBindings()
        throw FatalDependencyValidationException(errors, data.categories.mapValues { (_, names) ->
            names.mapTo(linkedSetOf(), ::type)
        })
    }

    companion object {
        private val logger = LoggerFactory.getLogger("KatalystAot")

        /** Set to `true` by the Gradle plugin on a test task whose plan was generated (opt-in). */
        const val TEST_PLANS_PROPERTY = "katalyst.aot.test.plans"

        /** The plan for the scan packages actually requested: the plan itself, or its re-link from the indexed facts. */
        private fun relinked(data: PlanData, roots: List<String>?, loader: ClassLoader): PlanData {
            if (!data.testPlan || roots == null) return data
            val started = System.nanoTime()
            val resource = checkNotNull(loader.getResource(ViewIndex.RESOURCE)) { "plan has no view index for re-linking" }
            val index = resource.openStream().buffered().use { ViewIndex.read(DataInputStream(it)) }
            return PlanRelink.relink(data, index, roots).also {
                logger.debug("Katalyst AOT plan re-linked for {} in {} ms", roots, (System.nanoTime() - started) / 1_000_000.0)
            }
        }

        fun select(packages: Array<String>, testing: Boolean): LoadedPlan? =
            selectPlan(packages, testing).also(AotPlanAccess::use)

        private fun selectPlan(packages: Array<String>, testing: Boolean): LoadedPlan? {
            // Test bootstraps use runtime discovery unless the build generated a test plan and the run opted in.
            if (testing && !System.getProperty(TEST_PLANS_PROPERTY).equals("true", true)) {
                logger.info("Katalyst discovery path: runtime (test bootstrap)")
                return null
            }
            val strict = System.getProperty("katalyst.aot.strict").equals("true", true) ||
                System.getenv("KATALYST_AOT_STRICT").equals("true", true)
            val result = StartupPhaseTimer.measure("aot-plan-load") {
                runCatching {
                    check(!System.getProperty("katalyst.aot.enabled").equals("false", true)) { "disabled" }
                    load(packages.asList(), testing, verifyMain = !testing)
                }
            }
            val plan = result.getOrElse { failure ->
                if (failure is ProductionPlanMismatch || (failure is Error && failure !is LinkageError)) throw failure
                if (strict) {
                    logger.info("Katalyst discovery path: unavailable ({})", failure.message)
                    throw IllegalStateException("Katalyst AOT plan is required: ${failure.message}", failure)
                }
                logger.info("Katalyst discovery path: runtime ({})", failure.message)
                return null
            }
            // `-Dkatalyst.aot.prefetch=false` turns the class pre-loading thread off (diagnostics, one-CPU hosts).
            if (!System.getProperty("katalyst.aot.prefetch").equals("false", true)) plan.prefetchClasses()
            logger.info("Katalyst discovery path: AOT")
            return plan
        }

        fun load(packages: List<String>? = null, testing: Boolean = false, verifyMain: Boolean = false): LoadedPlan {
            val loader = Thread.currentThread().contextClassLoader
            check(loader == ClassLoader.getSystemClassLoader() && loader == LoadedPlan::class.java.classLoader) {
                "unsupported launch classloader"
            }
            // The first plan on the search path wins; it must live in the application part of the sealed
            // classpath (checked below), so a plan packaged inside a dependency can never be selected.
            val resource = checkNotNull(loader.getResource(PlanFormat.RESOURCE)) { "no plan found" }
            val data = resource.openStream().buffered().use { PlanFormat.read(DataInputStream(it)) }
            fun selectedView(): LoadedPlan {
                check(data.testPlan == testing) { "expected a ${if (testing) "test" else "production"} plan" }
                val roots = if (testing) {
                    packages?.let(DiscoveryRules::roots)?.also {
                        check(PlanRelink.covers(data.roots, it)) {
                            "scan packages $it are outside test plan coverage ${data.roots}"
                        }
                    }
                } else {
                    productionRoots(data, packages, verifyMain)
                }
                return LoadedPlan(relinked(data, roots, loader), loader)
            }

            check(Runtime.version().feature() == data.javaVersion) {
                "JVM feature version ${Runtime.version().feature()} differs from plan version ${data.javaVersion}"
            }
            val planOrigin = when (resource.protocol) {
                "jar" -> File((resource.openConnection() as JarURLConnection).jarFileURL.toURI())
                "file" -> generateSequence(File(resource.toURI())) { it.parentFile }
                    .drop(PlanFormat.RESOURCE.count { it == '/' } + 1).first()
                else -> error("unsupported plan URL protocol ${resource.protocol}")
            }
            val dependencyCount = data.classpath.dependencies.size
            val split = ClasspathSeal.launchSplit(dependencyCount)
            val launch = if (split != null) null else ClasspathSeal.launchClasspath()
            if (launch != null && launch.size == 1 && launch.single().isFile) {
                // A single archive (Shadow / fat jar): application and dependency classes share one jar, so the
                // per-jar comparison does not apply. The build sealed the archive after proving it holds exactly
                // the classes the plan was linked against; here the seal must still match its central directory.
                val archive = launch.single()
                check(planOrigin.canonicalFile == archive) { "plan origin is outside the application classpath" }
                val sealStart = System.nanoTime()
                ArchiveSeal.verify(archive)?.let { reason -> error(reason) }
                logger.debug("Katalyst AOT archive seal checked in {} ms", (System.nanoTime() - sealStart) / 1_000_000.0)
                return selectedView()
            }
            val (launched, dependencies) = split ?: run {
                val origins = checkNotNull(launch)
                val head = origins.size - dependencyCount
                check(head > 0) { "runtime classpath is missing plan inputs" }
                origins.take(head) to origins.drop(head)
            }
            // Gradle's test worker puts its own bootstrap jar in front of the test classpath; it holds no application classes.
            val app = if (System.getProperty(TEST_PLANS_PROPERTY).equals("true", true)) {
                launched.filterNot { it.name == "gradle-worker.jar" }
            } else launched
            check(planOrigin.canonicalFile in app) { "plan origin is outside the application classpath" }
            val sealStart = System.nanoTime()
            val current = ClasspathSeal.compute(app, dependencies, data.javaVersion)
            logger.debug("Katalyst AOT seal of {} dependencies checked in {} ms", dependencies.size,
                (System.nanoTime() - sealStart) / 1_000_000.0)
            check(current.matches(data.classpath)) { "runtime classpath differs from the linked application" }
            return selectedView()
        }

        private fun productionRoots(data: PlanData, packages: List<String>?, verifyMain: Boolean): List<String>? {
            val launch = "${data.mainClass}.main"
            if (verifyMain) {
                val actualMain = StackWalker.getInstance().walk { frames ->
                    frames.filter { it.methodName == "main" && it.descriptor == "([Ljava/lang/String;)V" }
                        .reduce { _, outer -> outer }.map { it.className }.orElse(null)
                }
                if (actualMain != null && actualMain != data.mainClass) {
                    throw ProductionPlanMismatch(
                        "Katalyst plan for $launch cannot launch $actualMain.main. Rebuild the plan for $actualMain.main.",
                    )
                }
            }
            if (packages == null) return null
            val actual = try {
                DiscoveryRules.roots(packages)
            } catch (failure: IllegalArgumentException) {
                throw rootMismatch(launch, data.roots, packages, failure.message.orEmpty())
            }
            if (actual != data.roots || actual.isEmpty()) {
                val detail = if (actual.isEmpty()) DiscoveryRules.EMPTY_ROOTS else ""
                throw rootMismatch(launch, data.roots, actual, detail)
            }
            return actual
        }

        private fun rootMismatch(launch: String, expected: List<String>, actual: List<String>, detail: String) =
            ProductionPlanMismatch(
                "Katalyst scanPackages mismatch for $launch. Expected $expected, actual $actual. " +
                    (if (detail.isEmpty()) "" else "$detail ") +
                    "Match the final DSL scanPackages call to ${DiscoveryRules.ROOTS_DECLARATION} and rebuild the launch.",
            )

        private class ProductionPlanMismatch(message: String) : IllegalStateException(message)
    }
}
