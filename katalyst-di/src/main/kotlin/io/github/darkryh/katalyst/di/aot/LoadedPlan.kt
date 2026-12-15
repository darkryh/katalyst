package io.github.darkryh.katalyst.di.aot

import io.github.darkryh.katalyst.core.di.KatalystContainer
import io.github.darkryh.katalyst.core.startup.StartupPhaseTimer
import io.github.darkryh.katalyst.discovery.model.ArchiveSeal
import io.github.darkryh.katalyst.discovery.model.ClasspathSeal
import io.github.darkryh.katalyst.discovery.model.DiscoveryRules
import io.github.darkryh.katalyst.discovery.model.GenerationManifest
import io.github.darkryh.katalyst.discovery.model.NativeStamp
import io.github.darkryh.katalyst.discovery.model.PlanComponent
import io.github.darkryh.katalyst.discovery.model.PlanData
import io.github.darkryh.katalyst.discovery.model.PlanRoute
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import io.github.darkryh.katalyst.discovery.model.PlanRelink
import io.github.darkryh.katalyst.discovery.model.ResourceOverlay
import io.github.darkryh.katalyst.discovery.model.ViewIndex
import org.slf4j.LoggerFactory
import org.slf4j.helpers.NOPLoggerFactory
import org.slf4j.spi.SLF4JServiceProvider
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.File
import java.util.Properties
import java.util.ServiceConfigurationError
import java.util.ServiceLoader
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import kotlin.reflect.KClass

internal val nativeRuntime: Boolean = System.getProperty("org.graalvm.nativeimage.imagecode") == "runtime"

internal open class LoadedPlan(val data: PlanData, val loader: ClassLoader, generated: Set<String>? = null) {
    val sections = AotPlanAccess.BootPlan(data.sections, loader, generated)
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

    private val typeIndices by lazy(LazyThreadSafetyMode.NONE) {
        HashMap<String, Int>(data.types.size * 2).also { data.types.forEachIndexed { index, name -> it[name] = index } }
    }

    /** The class literal the linker generated for [name], loaded but not initialized. */
    open fun type(name: String): KClass<*> {
        val index = checkNotNull(typeIndices[name]) { "Type $name is not in the generated registry. Rebuild the Katalyst plan." }
        return try {
            callSites.type(index)
        } catch (failure: NoClassDefFoundError) {
            // Report a class missing from the launch like a lookup by name does.
            throw (failure.cause as? ClassNotFoundException)?.takeIf { it.message == name } ?: failure
        }.kotlin
    }

    /** The generated registry, defined once on first use. */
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

    fun routeInstaller(route: PlanRoute, container: KatalystContainer): ((Any) -> Unit)? =
        route.installer.takeIf { it != PlanFormat.NO_CALL_SITE }
            ?.let { index -> { receiver -> callSites.install(index, receiver, container) } }

    /** Reads a table instance from its site. */
    fun table(site: Int): Any = callSites.table(site)

    fun readProperty(site: Int, instance: Any): Any? = callSites.read(site, instance)

    fun writeProperty(site: Int, instance: Any, value: Any) = callSites.write(site, instance, value)

    companion object {
        private val logger = LoggerFactory.getLogger("KatalystAot")

        /** The plan for the scan packages actually requested: the plan itself, or its re-link from the indexed facts. */
        private fun relinked(data: PlanData, roots: List<String>?, view: ViewIndex?): PlanData {
            if (!data.testPlan) return data
            val index = checkNotNull(view) { "plan has no view index for re-linking" }
            check(index.roots == data.roots) { "view index roots differ from test plan coverage" }
            val names = index.classes.mapTo(hashSetOf()) { it.name }
            check(data.components.all { it.name in names } && data.tables.all { it in names } &&
                data.configs.all { it in names } && data.routes.all { it.owner in names }) {
                "view index is missing symbols from the test plan"
            }
            if (roots == null) return data
            val started = System.nanoTime()
            return PlanRelink.relink(data, index, roots).also {
                logger.debug("Katalyst AOT plan re-linked for {} in {} ms", roots, (System.nanoTime() - started) / 1_000_000.0)
            }
        }

        /**
         * The plan of this launch; a launch without a usable plan does not boot. Which kind of plan it is comes from the plan itself: a production plan is the one
         * exact view of its entry point, a test plan covers a suite and serves each boot's own (narrower) roots.
         */
        fun select(packages: Array<String>): LoadedPlan {
            AotPlanAccess.use(null)
            return selectPlan(packages).also(AotPlanAccess::use)
        }

        private fun selectPlan(packages: Array<String>): LoadedPlan {
            val result = StartupPhaseTimer.measure("aot-plan-load") {
                runCatching { load(packages.asList(), verifyMain = true) }
            }
            val plan = result.getOrElse { failure ->
                if (failure is ProductionPlanMismatch || (failure is Error && failure !is LinkageError)) throw failure
                logger.info("Katalyst discovery path: unavailable ({})", failure.message)
                throw IllegalStateException("Katalyst AOT plan is required: ${failure.message}", failure)
            }
            // `-Dkatalyst.aot.prefetch=false` turns the class pre-loading thread off (diagnostics, one-CPU hosts).
            if (!nativeRuntime && !System.getProperty("katalyst.aot.prefetch").equals("false", true)) plan.prefetchClasses()
            logger.info("Katalyst discovery path: AOT")
            return plan
        }

        fun load(packages: List<String>? = null, verifyMain: Boolean = false): LoadedPlan {
            if (nativeRuntime) return loadNative(LoadedPlan::class.java.classLoader, packages, verifyMain)
            val loader = Thread.currentThread().contextClassLoader
            check(loader == ClassLoader.getSystemClassLoader() && loader == LoadedPlan::class.java.classLoader) {
                "unsupported launch classloader"
            }
            // The first plan on the search path wins; it must live in the application part of the sealed
            // classpath (checked below), so a plan packaged inside a dependency can never be selected.
            val resource = checkNotNull(loader.getResource(PlanFormat.RESOURCE)) { "no plan found" }
            StartupPhaseTimer.measure("aot-plan-unique") { rejectCompetingProductionPlans(loader, resource) }
            val entries = System.getProperty("java.class.path").split(File.pathSeparatorChar)
            val processors = Runtime.getRuntime().availableProcessors()
            // Explicit classpath fingerprints do not depend on the plan. Overlap them with generation
            // verification on larger launches when there are spare CPUs.
            val generationTask = if (entries.size >= 32 && processors > 1) {
                FutureTask {
                    GenerationManifest.load(loader, resource, parallel = processors > 5)
                }.also { task ->
                    Thread(task, "katalyst-generation").apply { isDaemon = true }.start()
                }
            } else null
            val launch = entries.map { File(it.ifEmpty { "." }).toPath().toAbsolutePath().normalize().toFile() }.distinct()
            val planOrigin = GenerationManifest.origin(resource)
            val preparationStart = System.nanoTime()
            val prepared = generationTask?.let { runCatching { ClasspathSeal.prepareLaunch(launch) } }
            val preparationNanos = System.nanoTime() - preparationStart
            val generation = if (generationTask == null) GenerationManifest.load(loader, resource) else try {
                generationTask.get()
            } catch (failure: ExecutionException) {
                throw checkNotNull(failure.cause)
            }
            val data = generation.data
            val testing = data.testPlan
            fun selectedView(): LoadedPlan {
                val roots = if (testing) {
                    packages?.let(DiscoveryRules::roots)?.also {
                        check(PlanRelink.covers(data.roots, it)) {
                            val uncovered = it.filterNot { root -> PlanRelink.covers(data.roots, listOf(root)) }
                            val project = data.sections[PlanFormat.TEST_PROJECT_SECTION]?.decodeToString().orEmpty()
                            val owner = if (project.isEmpty()) "the Gradle project that runs this test" else "Gradle project '$project'"
                            "scan packages $uncovered are outside test plan coverage ${data.roots}. " +
                                "Add them to `katalyst { testScanPackages }` in $owner, or depend on the project that contains them."
                        }
                    }
                } else {
                    productionRoots(data, packages, verifyMain)
                }
                val linked = relinked(data, roots, generation.index)
                if (verifyMain) {
                    val archiveName = planOrigin.takeIf { it.isFile }?.let { origin ->
                        runCatching {
                            java.util.jar.JarFile(origin).use { it.manifest?.mainAttributes?.getValue("Application-Name") }
                        }.getOrNull() ?: origin.nameWithoutExtension
                    }
                    BootstrapInventory.select(linked, archiveName)
                }
                return LoadedPlan(linked, loader, generation.classes)
            }

            check(Runtime.version().feature() == data.javaVersion) {
                "JVM feature version ${Runtime.version().feature()} differs from plan version ${data.javaVersion}"
            }
            val sealStart = System.nanoTime()
            // The JVM reports the path it was started with; the plan origin is the real location of the archive.
            fun real(file: File): File = runCatching { file.canonicalFile }.getOrElse { file }
            val archive = real(planOrigin).takeIf { origin -> origin.isFile && launch.any { real(it) == origin } }
            val fatFailure = archive?.let(ArchiveSeal::verify)
            if (archive != null && fatFailure == null) {
                launch.filterNot { real(it) == archive }.forEach(::verifyResourceOverlay)
            } else {
                if (fatFailure != null && !fatFailure.startsWith("archive carries no Katalyst seal")) error(fatFailure)
                if (prepared != null && !testing) {
                    data.classpath.verify(prepared.getOrThrow(), planOrigin, data.javaVersion)
                } else {
                    data.classpath.verify(launch, planOrigin, data.javaVersion, testing)
                }
            }
            val sealNanos = System.nanoTime() - sealStart + if (prepared != null && !testing) preparationNanos else 0
            logger.debug("Katalyst AOT seal of {} dependencies checked in {} ms", data.classpath.dependencies.size,
                sealNanos / 1_000_000.0)
            return selectedView()
        }

        /**
         * Lets an image draw text. The JDK loads no font without `java.home`, which an image does not have, and asks
         * fontconfig for the fonts of the system only when `java.home` has a `lib` directory without a font
         * configuration of its own. `/usr` is such a directory on every Linux. The JDK also shapes text through foreign
         * function calls, whose metadata cannot be conditional in GraalVM 25. Its JNI implementation of the same code needs
         * only the conditional java-desktop metadata.
         */
        internal fun prepareText(properties: Properties) {
            properties.putIfAbsent("java.home", "/usr")
            properties.putIfAbsent("sun.font.layout.ffm", "false")
        }

        internal fun loadNative(loader: ClassLoader, packages: List<String>?, verifyMain: Boolean): LoadedPlan {
            prepareText(System.getProperties())
            val bytes = checkNotNull(loader.getResourceAsStream(PlanFormat.RESOURCE)) {
                "No Katalyst boot plan in native image. Rebuild with nativeCompile."
            }.use { it.readBytes() }
            NativeStamp.requireVerified(bytes, loader.getResourceAsStream(NativeStamp.RESOURCE)?.use { it.readBytes() })
            // SLF4J also returns NOP when it catches a ServiceConfigurationError. Replay only
            // that lookup to distinguish a broken descriptor from no provider or a deliberate NOP.
            if (LoggerFactory.getILoggerFactory() is NOPLoggerFactory) {
                try {
                    ServiceLoader.load(SLF4JServiceProvider::class.java, LoggerFactory::class.java.classLoader).toList()
                } catch (error: ServiceConfigurationError) {
                    throw IllegalStateException(
                        "Native image cannot load an advertised SLF4J provider: ${error.message}. " +
                            "Check its service file and constructor metadata, then rebuild with nativeCompile.",
                        error,
                    )
                }
            }
            val data = DataInputStream(bytes.inputStream()).use(PlanFormat::read)
            check(!data.testPlan && !data.mainClass.isNullOrBlank()) { "Native boot requires a production plan" }
            // nativeCompile checked the entry point against this stamped plan. There is no JVM launcher frame.
            productionRoots(data, packages, verifyMain = false)
            if (verifyMain) BootstrapInventory.select(data, null)
            return LoadedPlan(data, loader)
        }

        private fun verifyResourceOverlay(entry: File) {
            val reason = ResourceOverlay.rejection(entry) ?: return
            error("Fat archive classpath extras must be resource-only directories: $reason")
        }

        /**
         * A launch has exactly one production plan. Plans ahead of it on the search path may be test plans, but a
         * second production plan anywhere on the path would make the winner depend on classpath order, so the launch
         * stops here, before any container activation, naming both origins. The common case, a single plan resource,
         * costs one enumeration and no decoding.
         */
        internal fun rejectCompetingProductionPlans(loader: ClassLoader, first: java.net.URL) {
            val urls = loader.getResources(PlanFormat.RESOURCE).toList()
            if (urls.size < 2) return
            val production = urls.filter { url ->
                try {
                    val plan = url.openStream().use { DataInputStream(BufferedInputStream(it)).use(PlanFormat::read) }
                    !plan.testPlan
                } catch (failure: Exception) {
                    logger.warn("Katalyst ignoring unreadable additional plan at {}: {}", url, failure.message)
                    false
                }
            }
            if (production.size > 1) {
                throw ProductionPlanMismatch(
                    "Katalyst found more than one production plan: ${production.joinToString(" and ") { GenerationManifest.origin(it).path }}. " +
                        "Exactly one production plan may be on the classpath (selected plan: ${GenerationManifest.origin(first).path}). " +
                        "Remove the stale or duplicate archive and rebuild the launch.",
                )
            }
        }

        private fun productionRoots(data: PlanData, packages: List<String>?, verifyMain: Boolean): List<String>? {
            val launch = "${data.mainClass}.main"
            if (verifyMain) {
                // JDK 25 needs the class reference option to read a frame's method descriptor.
                val actualMain = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).walk { frames ->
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
