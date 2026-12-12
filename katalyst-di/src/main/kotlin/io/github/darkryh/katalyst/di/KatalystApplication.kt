package io.github.darkryh.katalyst.di


import io.github.darkryh.katalyst.core.annotation.KatalystInternalApi
import io.github.darkryh.katalyst.core.component.Component
import io.github.darkryh.katalyst.config.DatabaseConfig
import io.github.darkryh.katalyst.core.config.ConfigProvider
import io.github.darkryh.katalyst.core.di.KatalystContainerProvider
import io.github.darkryh.katalyst.core.di.getAll
import io.github.darkryh.katalyst.core.dsl.KatalystDslMarker
import io.github.darkryh.katalyst.di.aot.nativeRuntime
import io.github.darkryh.katalyst.di.config.CommandLineConfigProvider
import io.github.darkryh.katalyst.di.config.BootstrapArgs
import io.github.darkryh.katalyst.di.config.BootstrapArgsHolder
import io.github.darkryh.katalyst.di.config.DatabaseConfigurationBuilder
import io.github.darkryh.katalyst.di.config.bootstrapKatalystContainerInternal
import io.github.darkryh.katalyst.di.config.runPreStartInitializers
import io.github.darkryh.katalyst.di.config.KatalystServerEngine
import io.github.darkryh.katalyst.di.config.ServerConfiguration
import io.github.darkryh.katalyst.di.config.ServerDeploymentConfiguration
import io.github.darkryh.katalyst.di.config.ServerConfigurationResolver
import io.github.darkryh.katalyst.di.config.SchemaManagementBuilder
import io.github.darkryh.katalyst.di.config.SchemaManagementOptions
import io.github.darkryh.katalyst.core.startup.StartupPhaseTimer
import io.github.darkryh.katalyst.di.config.runRuntimeReadyInitializers
import io.github.darkryh.katalyst.core.lifecycle.ApplicationShutdown
import io.github.darkryh.katalyst.di.config.stopKatalystStandalone
import io.github.darkryh.katalyst.di.config.wrap
import io.github.darkryh.katalyst.di.exception.KatalystDIException
import io.github.darkryh.katalyst.di.internal.KtorModuleRegistry
import io.github.darkryh.katalyst.ktor.KtorModule
import io.github.darkryh.katalyst.di.feature.KatalystBeanEngine
import io.github.darkryh.katalyst.di.feature.KatalystFeature
import io.github.darkryh.katalyst.di.lifecycle.lifecycleReadiness
import io.github.darkryh.katalyst.di.lifecycle.BootstrapLifecycle
import io.github.darkryh.katalyst.di.lifecycle.StartupWarnings
import io.github.darkryh.katalyst.di.lifecycle.LifecycleStatusReport
import io.github.darkryh.katalyst.di.lifecycle.BootstrapProgress
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStarted
import io.ktor.server.application.ApplicationStarting
import io.ktor.server.application.ApplicationStopPreparing
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.ServerReady
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Katalyst Application DSL Builder.
 *
 * Provides a fluent configuration interface for setting up a Ktor application
 * with Katalyst library dependencies, services, repositories, and other components.
 *
 * **Usage:**
 * ```kotlin
 * fun main(args: Array<String>) = katalystApplication(args) {
 *     enableYamlConfiguration()
 *     scanPackages("com.example.app")
 * }
 * ```
 *
 * The `katalystApplication` block automatically:
 * 1. Initializes the installed bean container with all Katalyst modules
 * 2. Configures the Ktor application through Application.module()
 * 3. Ensures all services, repositories, and validators are available
 * 4. Starts the server engine
 *
 * Developers can optionally add custom configuration in Application.module():
 * ```kotlin
 * fun Application.module() {
 *     // Library automatically handles DI setup here
 *     // Add any custom configuration:
 *     customMiddleware()
 *     additionalRoutes()
 * }
 * ```
 *
 * Optional Katalyst modules (scheduler, events, websockets, etc.) contribute their own
 * `enableX()` extension functions to the `features { ... }` scope. Simply add the
 * dependency for the feature you need and call the extension inside that block.
 */
@KatalystDslMarker
class KatalystApplicationBuilder(
    private val bootstrapArgs: BootstrapArgs = BootstrapArgs.EMPTY
) {
    private val logger = LoggerFactory.getLogger("KatalystApplication")
    private val serverConfigurationResolver = ServerConfigurationResolver(
        bootstrapArgs = bootstrapArgs,
        logger = logger,
        configurationSource = { configurationSource },
    )

    private var databaseConfig: DatabaseConfig? = null
    private var beanEngine: KatalystBeanEngine? = null
    private var configurationSource: ConfigProvider? = null
    private val features: MutableList<KatalystFeature> = mutableListOf()
    private var componentScanPackages: Array<String> = emptyArray()
    private var selectedEngine: EmbeddedServer<ApplicationEngine, ApplicationEngine.Configuration>? = null
    private var cachedDeploymentConfiguration: ServerDeploymentConfiguration? = null
    private var schemaManagement: SchemaManagementOptions = SchemaManagementOptions()
    private var discoveredRegistryModules: List<KtorModule>? = null

    /**
     * Provide the database configuration used to bootstrap core persistence infrastructure.
     */
    fun database(config: DatabaseConfig): KatalystApplicationBuilder {
        logger.debug("Database configuration supplied for Katalyst DI")

        this.databaseConfig = config

        return this
    }

    /**
     * Configure the database through the application DSL.
     *
     * Call `fromConfiguration()` inside this block to read standard `database.*`
     * keys from the installed [ConfigProvider], then override any Hikari/Exposed
     * values explicitly in code.
     */
    fun database(configure: DatabaseConfigurationBuilder.() -> Unit): KatalystApplicationBuilder {
        databaseConfig = DatabaseConfigurationBuilder(configurationSource)
            .apply(configure)
            .build()
            .also { config ->
                logger.debug("Database configuration supplied through DSL: url={}, driver={}", config.url, config.driver)
            }
        return this
    }

    /**
     * Provide the configuration source used during bootstrap and by configuration-backed features.
     *
     * Katalyst does not auto-select a YAML/properties implementation from the classpath. Applications
     * must explicitly choose one, for example through `enableYamlConfiguration()` from
     * `katalyst-config-yaml`, or by passing a custom source here.
     */
    @OptIn(KatalystInternalApi::class)
    fun configuration(source: ConfigProvider): KatalystApplicationBuilder {
        logger.debug("Configuration source supplied: {}", source::class.qualifiedName)
        // Real `-P:key=value` options sit above the files for the application as they do for the engine.
        this.configurationSource = withCommandLineOptions(source)
        return this
    }

    /**
     * Returns [source] with the real `-P:key=value` command-line options of this launch layered above it, or
     * [source] itself when there are none. [configuration] applies this to every source it receives; a feature
     * that registers the provider as a bean calls it too, so the bean and the bootstrap source are the same.
     */
    @KatalystInternalApi
    fun withCommandLineOptions(source: ConfigProvider): ConfigProvider =
        CommandLineConfigProvider.overlay(source, bootstrapArgs.ktorArgs)

    /**
     * Select the bean/injection engine used by Katalyst bootstrap.
     *
     * Katalyst does not auto-select an adapter from the classpath. Applications must
     * explicitly install one so the selected dependency injection backend is obvious
     * and future adapters can coexist safely.
     */
    fun beanEngine(engine: KatalystBeanEngine): KatalystApplicationBuilder {
        logger.debug("Bean engine selected: {}", engine.id)
        this.beanEngine = engine
        return this
    }

    /**
     * Sets the application discovery roots. Each root includes its package and descendants.
     *
     * If called more than once, the final call supplies the complete root set. For a linked
     * production launch, the set must contain at least one valid package and match the build plan.
     */
    fun scanPackages(vararg packages: String): KatalystApplicationBuilder {
        logger.debug("Setting component scan packages: {}", packages.joinToString(", "))

        @Suppress("UNCHECKED_CAST")
        val copy = packages.clone() as Array<String>

        this.componentScanPackages = copy

        return this
    }

    /**
     * Configure how Katalyst handles discovered and explicitly included database tables during boot.
     *
     * [scanPackages] selects Katalyst tables and Exposed objects that implement
     * [io.github.darkryh.katalyst.core.persistence.SchemaTable].
     */
    fun schema(configure: SchemaManagementBuilder.() -> Unit): KatalystApplicationBuilder {
        schemaManagement = SchemaManagementBuilder().apply(configure).build()
        return this
    }

    /**
     * Configure optional Katalyst features such as scheduler, events, migrations,
     * WebSockets, and server deployment configuration.
     */
    fun features(configure: KatalystFeaturesBuilder.() -> Unit): KatalystApplicationBuilder {
        KatalystFeaturesBuilder(this).apply(configure)
        return this
    }

    init {
        // Always include server configuration feature (part of DI module)
        loadOptionalFeature("io.github.darkryh.katalyst.di.feature.ServerConfigurationFeature")
            ?.also { features += it; logger.debug("Registered feature: {}", it.id) }

        // Auto-attach the observability telemetry feature when katalyst-telemetry is on the classpath.
        // Purely reflective (runCatching-guarded) so katalyst-di keeps NO compile edge to telemetry.
        loadOptionalFeature("io.github.darkryh.katalyst.telemetry.TelemetryFeature")
            ?.also { features += it; logger.debug("Registered feature: {}", it.id) }

        // Auto-attach the embedded TUI inspector when katalyst-tui is on the classpath. Must come
        // after TelemetryFeature: its bean-module pass starts the loopback transport and writes the
        // BOOTING descriptor the TUI discovers. Real TTY -> the inspector takes the console at boot
        // start (bootstrap progress view); no TTY -> a one-time how-to warning after boot.
        loadOptionalFeature("io.github.darkryh.katalyst.tui.embedded.EmbeddedTuiFeature")
            ?.also { features += it; logger.debug("Registered feature: {}", it.id) }
    }

    private fun loadOptionalFeature(className: String): KatalystFeature? =
        runCatching {
            val clazz = Class.forName(className)
            if (nativeRuntime) return@runCatching clazz.getField("INSTANCE").get(null) as KatalystFeature
            val instance = clazz.kotlin.objectInstance
                ?: runCatching { clazz.getField("INSTANCE").get(null) }.getOrNull()
                ?: clazz.getDeclaredConstructor().newInstance()
            instance as? KatalystFeature
        }.onFailure { error ->
            if (nativeRuntime && (error !is ClassNotFoundException || className.endsWith(".ServerConfigurationFeature"))) {
                throw IllegalStateException("Cannot load Katalyst native feature $className", error)
            }
            logger.debug("Optional feature {} not loaded: {}", className, error.message)
        }.getOrNull()

    /**
     * Explicitly select the Ktor engine for this application.
     *
     * **This is mandatory** - you must call this function before calling initializeDI().
     *
     * **Usage:**
     * ```kotlin
     * fun main(args: Array<String>) = katalystApplication(args) {
     *     enableYamlConfiguration()
     *     scanPackages("com.example.app")
     *     engine(NettyServer)  // Explicit engine selection - REQUIRED
     * }
     * ```
     *
     * Available engines:
     * - NettyServer (high performance, asynchronous)
     * - JettyServer (mature, thread-pool based)
     * - CioServer (pure Kotlin coroutines, lightweight)
     *
     * @param engine The engine to use (NettyServer, JettyServer, or CioServer)
     * @return This builder for method chaining
     * @throws IllegalStateException if initializeDI() is called without setting an engine
     */
    fun engine(engine: EmbeddedServer<ApplicationEngine, ApplicationEngine.Configuration>): KatalystApplicationBuilder {
        this.selectedEngine = engine
        return this
    }

    /**
     * Explicitly select the Ktor engine provider for this application.
     */
    fun engine(engine: KatalystServerEngine): KatalystApplicationBuilder =
        engine(engine.build())

    /**
     * Registers an optional feature (scheduler, events, websockets, etc.).
     */
    fun feature(feature: KatalystFeature): KatalystApplicationBuilder {
        if (features.any { it.id == feature.id }) {
            logger.debug("Feature {} already registered - skipping duplicate", feature.id)
            return this
        }
        logger.debug("Registering optional feature: {}", feature.id)

        this.features += feature

        return this
    }

    internal fun registeredFeatures(): List<KatalystFeature> = features.toList()

    /**
     * Resolve server configuration using the explicitly selected engine.
     *
     * **Requires explicit engine selection** - engine() must be called before this method.
     *
     * **Configuration loading strategy:**
     * 1. Attempts to load from application.yaml via ServerDeploymentConfigurationLoader
     * 2. Falls back to sensible defaults if YAML loading is unavailable or fails
     *
     * For custom YAML loading behavior, call enableServerTuning() in the feature scope:
     * ```kotlin
     * fun main() = katalystApplication {
     *     engine(NettyServer)
     *     database(...)
     *     scanPackages(...)
     *     features {
     *         enableServerTuning()  // Customize YAML loading
     *     }
     * }
     * ```
     *
     * @return ServerConfiguration with the selected engine
     * @throws IllegalStateException if no engine was explicitly selected via engine()
     */
    internal fun resolveServerConfiguration(): ServerConfiguration {
        val engine = selectedEngine
            ?: throw IllegalStateException(
                "Engine must be explicitly selected before initializing Katalyst DI. " +
                "Call engine(YourEngine) in the katalystApplication block. " +
                "Available engines: NettyServer, JettyServer, CioServer. " +
                "Example: engine(NettyServer)"
            )

        val deployment = cachedDeploymentConfiguration ?: serverConfigurationResolver
            .resolveDeployment()
            .also { cachedDeploymentConfiguration = it }

        return ServerConfiguration(
            engine = engine,
            deployment = deployment
        ).also {
            logger.debug("Server bound to {}:{}", it.deployment.host, it.deployment.port)
        }
    }

    private fun resolveBeanEngineOrThrow(): KatalystBeanEngine =
        beanEngine ?: throw IllegalStateException(
            "Bean engine must be explicitly selected before starting Katalyst. " +
                "Call beanEngine(...) in the katalystApplication block. " +
                "For Koin, add `io.github.darkryh.katalyst:katalyst-koin-bean` and call `beanEngine(KoinBeanEngine)`."
        )

    /**
     * Initialize DI with all configured modules.
     */
    internal fun initializeDI() {
        val scanTargets = if (componentScanPackages.isNotEmpty()) componentScanPackages else emptyArray()

        // Resolve server configuration (auto-detect if not explicitly set)
        val resolvedServerConfig = resolveServerConfiguration()
        val selectedBeanEngine = resolveBeanEngineOrThrow()

        val featureSummary = if (features.isEmpty()) "none" else features.joinToString { it.id }

        logger.info("Initializing Katalyst DI (features={})", featureSummary)

        val container = bootstrapKatalystContainerInternal(
            databaseConfig = databaseConfig,
            beanEngine = selectedBeanEngine,
            scanPackages = scanTargets,
            features = registeredFeatures(),
            schemaManagement = schemaManagement,
            serverConfig = resolvedServerConfig,
            configurationSource = configurationSource,
        )
        runPreStartInitializers(container)

        logger.info("Katalyst DI initialized successfully")
    }

    /**
     * Configure the Ktor application with DI and all modules.
     */
    internal fun configureApplication(application: Application) {
        logger.info("Configuring Ktor application with Katalyst modules")

        val container = KatalystContainerProvider.current()
        // The optional feature registers this bean only after telemetry attaches successfully.
        val telemetryStoreType = if (features.any { it.id == "telemetry" }) runCatching {
            Class.forName("io.github.darkryh.katalyst.telemetry.store.TelemetryStore").kotlin
        }.onFailure { if (nativeRuntime) throw it }.getOrNull() else null
        if (telemetryStoreType != null && container.getOrNull(telemetryStoreType) != null) {
            io.github.darkryh.katalyst.ktor.telemetry.installKatalystHttpTelemetry(application)
        }

        runCatching { container.getAll<Component>().size }
            .onSuccess { size -> logger.debug("Auto-discovered components registered: {}", size) }
            .onFailure { error -> logger.warn("Unable to inspect auto-discovered components", error) }

        // IMPORTANT: Keep all discovered route functions (RouteFunctionModule instances are unique by identity)
        // A scanned module is present in BOTH the registry and the container, so the union has
        // to be deduplicated across both sources — deduplicating only within `containerModules`
        // leaves the overlap and installs the same module (and its routes) twice.
        // Identity, not class: distinct instances sharing a class are separate modules.
        // consume() drains the registry, but this function runs once per Ktor Application and a
        // dev-mode hot reload builds a new one. Route-function modules live ONLY in the registry,
        // so without keeping the first snapshot the reloaded Application would come up routeless.
        val registryModules = discoveredRegistryModules
            ?: KtorModuleRegistry.consume().also { discoveredRegistryModules = it }
        val containerModules = container.getAll<KtorModule>()
        val allModules = registryModules + containerModules
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<KtorModule, Boolean>())
        val duplicates = mutableListOf<String>()
        fun nameOf(module: KtorModule) =
            (module as? io.github.darkryh.katalyst.di.internal.RouteModuleMarker)?.routeName ?: module.javaClass.name

        val modules = allModules.filter { module ->
            seen.add(module).also { added -> if (!added) duplicates += nameOf(module) }
        }.sortedBy { it.order }
        val entries = modules.map { module ->
            val kind = if (module is io.github.darkryh.katalyst.di.internal.RouteModuleMarker) "route-function" else "module"
            KtorInstallationReport.Entry(nameOf(module), kind, module.order, installed = false)
        }.toMutableList()
        logger.info("Discovered {} Ktor module(s) for installation", modules.size)
        try {
            modules.forEachIndexed { index, module ->
                logger.debug("Installing Ktor module {}", entries[index].module)
                module.install(application)
                entries[index] = entries[index].copy(installed = true)
            }
        } finally {
            KtorInstallationReport.record(application, KtorInstallationReport.Snapshot(entries.toList(), duplicates.toList()))
        }

        logger.info("Ktor application configured successfully")
    }
}

/**
 * DSL receiver for optional Katalyst feature toggles.
 */
@KatalystDslMarker
class KatalystFeaturesBuilder internal constructor(
    private val application: KatalystApplicationBuilder,
) {
    /**
     * Register an optional feature with the enclosing application builder.
     */
    fun feature(feature: KatalystFeature): KatalystFeaturesBuilder {
        application.feature(feature)
        return this
    }

    /**
     * Install the configuration source on the enclosing application builder.
     *
     * Exposed here so configuration-backed feature toggles (e.g.
     * `enableYamlConfiguration()` from `katalyst-config-yaml`) can live inside the
     * `features { }` block. The source is recorded synchronously while the block runs,
     * which is before DI initialization and server-configuration resolution, so Phase-0
     * ordering is preserved.
     */
    fun configuration(source: ConfigProvider): KatalystFeaturesBuilder {
        application.configuration(source)
        return this
    }

    /** See [KatalystApplicationBuilder.withCommandLineOptions]. */
    @KatalystInternalApi
    fun withCommandLineOptions(source: ConfigProvider): ConfigProvider = application.withCommandLineOptions(source)
}

/**
 * Entry point DSL for Katalyst Ktor applications.
 *
 * Initializes all Katalyst library modules and dependency injection,
 * then executes the provided block (which typically starts the Ktor engine).
 *
 * **Usage:**
 * ```kotlin
 * fun main(args: Array<String>) = katalystApplication(args) {
 *     enableYamlConfiguration()
 *     scanPackages("com.example.app")
 * }
 * ```
 *
 * **With explicit engine selection:**
 * ```kotlin
 * fun main(args: Array<String>) = katalystApplication(args) {
 *     enableYamlConfiguration()
 *     scanPackages("com.example.app")
 *     engine(JettyServer)  // Explicitly select Jetty engine
 *     features {
 *         enableScheduler()
 *     }
 * }
 * ```
 *
 * The Application.module() function (defined in your Ktor app) is automatically called
 * by Ktor during startup. By the time it's called, all DI is pre-initialized.
 *
 * You can still add custom logic in Application.module():
 * ```kotlin
 * fun Application.module() {
 *     // DI is already initialized here
 *     // Add custom routes, middleware, or configuration:
 *     setupCustomMiddleware()
 *     installCustomPlugins()
 * }
 * ```
 *
 * @param block Configuration builder executed before the Ktor engine starts
 */
fun katalystApplication(
    args: Array<String> = emptyArray(),
    block: suspend KatalystApplicationBuilder.() -> Unit
) {
    val logger = LoggerFactory.getLogger("katalystApplication")
    val bootStart = System.nanoTime()

    val bootstrapArgs = BootstrapArgs.parse(args).also { it.applyProfileOverride() }
    // Held outside the try so the finally can still reach the server it started.
    var startedServer: EmbeddedServer<ApplicationEngine, ApplicationEngine.Configuration>? = null

    BootstrapArgsHolder.set(bootstrapArgs)
    try {
        // Constructing the builder loads optional features; a feature that takes over the console
        // (the embedded TUI) claims the banner too, so print only after they have had that chance.
        val builder = KatalystApplicationBuilder(bootstrapArgs)
        printKatalystBanner()
        logger.info("Starting Katalyst application")

        runBlocking {
            builder.block()
        }

        builder.initializeDI()
        BootstrapProgress.displayProgressSummary(includePending = false)
        StartupWarnings.display()
        val container = KatalystContainerProvider.current()
        val readiness = checkNotNull(container.lifecycleReadiness())
        val serverConfig = builder.resolveServerConfiguration()
        val embeddedServer = serverConfig.engine ?: throw IllegalStateException("There is not specified embeddedServer")

        // Ktor's application lifecycle events are raised per Application instance, not per process,
        // while Katalyst's bootstrap and teardown are process-wide, so a dev-mode hot reload must
        // not be mistaken for a shutdown. Ktor has shipped both reload orders: up to 3.5 it built
        // the replacement first and then stopped the superseded instance (Starting(new) before
        // Stopped(old)); from 3.6 it stops the current instance first and only then creates the
        // replacement, so the live count briefly drains to zero on every reload. What does tell
        // the two apart in every version is ApplicationStopPreparing: each engine (Netty, Jetty,
        // CIO, the test engine) raises it from engine.stop(), which EmbeddedServer.stop() calls
        // before destroying the application, while reload() never stops the engine.
        val liveApplications = AtomicInteger()
        val serverStopping = AtomicBoolean(false)

        embeddedServer.monitor.subscribe(ApplicationStopPreparing) {
            readiness.markStopping()
            serverStopping.set(true)
            if (liveApplications.get() == 0) {
                runCatching { stopKatalystStandalone() }
                    .onFailure { error -> logger.warn("Error while stopping Katalyst DI", error) }
            }
        }

        val configurationFailure = AtomicReference<Throwable>()
        val runtimeReadyFailure = AtomicReference<Throwable>()

        embeddedServer.monitor.subscribe(ApplicationStarting) { application ->
            configurationFailure.set(null)
            liveApplications.incrementAndGet()

            // PHASE 6: Ktor Engine Startup
            BootstrapProgress.startLifecycle(BootstrapLifecycle.HTTP_SERVER_STARTUP)
            logger.info(
                "LIFECYCLE_RUNTIME_READY_INITIALIZERS pending: will execute on ServerReady"
            )

            runCatching {
                val wrappedApplication = application.wrap(serverConfig.applicationWrapper)
                builder.configureApplication(wrappedApplication)
            }.onFailure { error ->
                logger.error("Failed to configure Ktor application", error)
                BootstrapProgress.failLifecycle(BootstrapLifecycle.HTTP_SERVER_STARTUP, error)
                configurationFailure.set(error)
            }
        }

        // Ktor logs and swallows failures from ApplicationStarting. ApplicationStarted
        // propagates failures out of createApplication, before the engine becomes ready.
        embeddedServer.monitor.subscribe(ApplicationStarted) {
            configurationFailure.getAndSet(null)?.let { throw it }
        }

        embeddedServer.monitor.subscribe(ServerReady) {
            val elapsedSeconds = (System.nanoTime() - bootStart) / 1_000_000_000.0
            logger.info("Katalyst started in {} s (actual)", String.format("%.3f", elapsedSeconds))

            runCatching {
                val connectors = runBlocking {
                    kotlinx.coroutines.withTimeoutOrNull(250) { embeddedServer.engine.resolvedConnectors() }
                } ?: return@runCatching
                val http = connectors.firstOrNull { it.type == io.ktor.server.engine.ConnectorType.HTTP }
                val https = connectors.firstOrNull { it.type == io.ktor.server.engine.ConnectorType.HTTPS }
                KtorInstallationReport.recordBoundAddresses(
                    embeddedServer.application,
                    KtorInstallationReport.BoundAddresses(http?.host ?: https?.host, http?.port, https?.port),
                )
            }.onFailure { error -> logger.debug("Could not read bound connectors", error) }
            BootstrapProgress.completeLifecycle(BootstrapLifecycle.HTTP_SERVER_STARTUP, "HTTP server is listening")

            val runtimeReadyResult = runCatching {
                runRuntimeReadyInitializers(container)
                readiness.markReady(container)
            }
            runtimeReadyResult.onFailure { error ->
                runtimeReadyFailure.set(error)
                readiness.markStopping()
                logger.error("Runtime-ready initialization failed after ServerReady", error)
                runCatching { embeddedServer.stop(500, 2_000) }
                    .onFailure { stopError -> logger.warn("Failed to stop server after runtime-ready failure", stopError) }
                return@subscribe
            }

            val elapsedNanos = System.nanoTime() - bootStart
            LifecycleStatusReport.recordWallClock(elapsedNanos / 1_000_000)
            StartupPhaseTimer.record(StartupPhaseTimer.BOOTSTRAP, elapsedNanos)
            logger.info(
                "Application startup complete: ready for traffic (server + runtime-ready lifecycle initialized)"
            )
            System.getProperty("katalyst.aot-cache.ready-file")?.let { file ->
                Files.createFile(Path.of(file))
                ApplicationShutdown.request("JVM AOT cache training")
            }
        }

        // ApplicationStopped, NOT ApplicationStopping. Ktor's destroyApplication() runs
        //     raise(ApplicationStopping) -> disposeAndJoin() -> raise(ApplicationStopped)
        // and dispatches both to the same handler list in subscription order. Katalyst subscribes
        // here, before start(), while an application's own KtorModules subscribe later - they are
        // installed from inside the ApplicationStarting handler above. Tearing down on
        // ApplicationStopping therefore closed the connection pool BEFORE the application's own
        // stop-my-background-work handlers ran, and every one of them found a dead pool. Waiting for
        // ApplicationStopped puts Katalyst last, where a framework belongs: the application gets the
        // whole Stopping phase with everything still working, and only then is any of it taken away.
        // Both events are raised inside EmbeddedServer.stop(), so this keeps the SIGINT property the
        // previous placement was chosen for.
        embeddedServer.monitor.subscribe(ApplicationStopped) {
            // A superseded Application leaving is a hot reload, not a shutdown: initializeDI() ran
            // once, before start(), so tearing Katalyst down here would close the pool, cancel the
            // scheduler and reset the container with nothing left to bootstrap them again. Another
            // live instance (Ktor <= 3.5 order) or no engine stop in progress (Ktor >= 3.6 order)
            // both mean a reload. If an engine ever failed to raise ApplicationStopPreparing, the
            // finally below still tears Katalyst down once start(wait = true) returns.
            val remaining = liveApplications.decrementAndGet()
            if (remaining > 0 || !serverStopping.get()) {
                logger.info("Ktor application instance replaced (reload) - Katalyst DI stays up")
                return@subscribe
            }

            // The last instance is gone, so the process really is shutting down. This has to happen
            // here and not only in the finally below: on SIGINT it is Ktor's own JVM shutdown hook
            // that calls EmbeddedServer.stop(), and the JVM may halt before the thread blocked in
            // start(wait = true) unwinds far enough to reach that finally.
            runCatching { stopKatalystStandalone() }
                .onFailure { error -> logger.warn("Error while stopping Katalyst DI", error) }
        }

        serverConfig.serverWrapper?.let { wrapper ->
            runCatching { wrapper(embeddedServer.engine) }
                .onFailure { error ->
                    logger.warn("Server wrapper execution failed: {}", error.message)
                    logger.debug("Full server wrapper error", error)
                }
        }

        startedServer = embeddedServer

        // Publish how this application stops, so something inside the process can ask for it — today
        // the telemetry transport, on behalf of the inspector's `/shutdown`. Stopping the embedded
        // server IS the shutdown: it releases start(wait = true), raises ApplicationStopping and
        // then ApplicationStopped (which runs stopKatalystStandalone above) and then unwinds
        // through the finally. That is the exact path SIGINT takes, so a requested shutdown and
        // Ctrl+C are the same shutdown.
        ApplicationShutdown.install(description = "embedded server stop") {
            readiness.markStopping()
            embeddedServer.stop()
        }

        // Ktor dispatches ServerReady through the monitor. Once that callback stops the engine,
        // start() can return or throw an engine error that would otherwise hide the failed hook.
        try {
            embeddedServer.start(wait = true)
        } catch (error: Throwable) {
            val hookFailure = runtimeReadyFailure.get() ?: throw error
            if (hookFailure !== error) hookFailure.addSuppressed(error)
            throw hookFailure
        }
        runtimeReadyFailure.get()?.let { throw it }

    } catch (e: KatalystDIException) {
        logger.debug("Katalyst DI startup failed", e)
        throw e
    } catch (e: Exception) {
        logger.error("Failed to start Katalyst application", e)
        throw e
    } finally {
        try {
            // Reaching here means this entry point is done. The shipped engines park inside
            // start(wait = true) until the server stops, but engine(...) takes any EmbeddedServer and
            // an engine that ignores `wait` returns straight away — stopping first keeps the teardown
            // ordered (drain, then drop the DI) instead of pulling the DI out from under a live server.
            KatalystContainerProvider.currentOrNull()?.lifecycleReadiness()?.markStopping()
            ApplicationShutdown.uninstall()
            startedServer?.let { server ->
                runCatching { server.stop() }
                    .onFailure { error -> logger.debug("Error while stopping the embedded server", error) }
            }
            stopKatalystStandalone()
        } finally {
            BootstrapArgsHolder.clear()
        }
    }
}

private fun printKatalystBanner() {
    // "false" means a console-owning feature (the embedded TUI) renders the banner itself —
    // inside its bootstrap splash — so printing it here would just duplicate it in scrollback.
    if (System.getProperty("katalyst.console.banner").equals("false", ignoreCase = true)) return
    val blue = "\u001B[94m"
    val reset = "\u001B[0m"
    val banner = """
██╗  ██╗  █████╗  ████████╗  █████╗  ██╗   ██╗   ██╗ ███████╗ ████████╗
██║ ██╔╝ ██╔══██╗ ╚══██╔══╝ ██╔══██╗ ██║   ╚██╗ ██╔╝ ██╔════╝ ╚══██╔══╝
█████╔╝  ███████║    ██║    ███████║ ██║    ╚████╔╝  ███████╗    ██║   
██╔═██╗  ██╔══██║    ██║    ██╔══██║ ██║     ╚██╔╝   ╚════██║    ██║   
██║  ██╗ ██║  ██║    ██║    ██║  ██║ ███████╗ ██║    ███████║    ██║   
╚═╝  ╚═╝ ╚═╝  ╚═╝    ╚═╝    ╚═╝  ╚═╝ ╚══════╝ ╚═╝    ╚══════╝    ╚═╝                                                              
    """.trimIndent()
    println("$blue$banner$reset")
}
