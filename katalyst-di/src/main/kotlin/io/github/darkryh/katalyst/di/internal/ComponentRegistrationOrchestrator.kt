package io.github.darkryh.katalyst.di.internal

import io.github.darkryh.katalyst.di.aot.LoadedPlan
import io.github.darkryh.katalyst.di.aot.RuntimeDiscovery
import io.github.darkryh.katalyst.discovery.model.DiscoveryRules
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import io.github.darkryh.katalyst.core.component.Component
import io.github.darkryh.katalyst.core.component.Service
import io.github.darkryh.katalyst.core.config.ConfigException
import io.github.darkryh.katalyst.core.config.ConfigProvider
import io.github.darkryh.katalyst.core.di.KatalystContainer
import io.github.darkryh.katalyst.core.di.getOrNull
import io.github.darkryh.katalyst.core.startup.PhaseAccumulator
import io.github.darkryh.katalyst.core.startup.StartupPhaseTimer
import io.github.darkryh.katalyst.di.analysis.ComponentOrderComputer
import io.github.darkryh.katalyst.di.discovery.DiscoverySnapshot
import io.github.darkryh.katalyst.di.discovery.DiscoverySnapshotBuilder
import io.github.darkryh.katalyst.di.exception.FatalDependencyValidationException
import io.github.darkryh.katalyst.di.exception.KatalystDIException
import io.github.darkryh.katalyst.di.feature.KatalystBeanEngine
import io.github.darkryh.katalyst.di.lifecycle.ReadyHook
import io.github.darkryh.katalyst.di.lifecycle.StartupHook
import io.github.darkryh.katalyst.di.planning.BindingPlan
import io.github.darkryh.katalyst.di.planning.BindingPlanBuilder
import io.github.darkryh.katalyst.di.validation.DependencyValidator
import io.github.darkryh.katalyst.events.EventHandler
import io.github.darkryh.katalyst.di.extension.ExtensionPoint
import io.github.darkryh.katalyst.di.extension.ExtensionPoints
import io.github.darkryh.katalyst.di.extension.RegistrationPhase
import io.github.darkryh.katalyst.events.bus.GlobalEventHandlerRegistry
import io.github.darkryh.katalyst.ktor.KtorModule
import io.github.darkryh.katalyst.migrations.KatalystMigration
import io.github.darkryh.katalyst.scanner.index.BootClasspathIndex
import io.github.darkryh.katalyst.repositories.CrudRepository
import org.slf4j.LoggerFactory
import java.lang.reflect.InvocationTargetException
import kotlin.reflect.KClass

private val logger = LoggerFactory.getLogger("ComponentRegistrationOrchestrator")

/**
 * Orchestrates the enhanced component discovery and registration process.
 *
 * This class coordinates all phases of the new DI system:
 * 1. Component discovery (existing logic from AutoBindingRegistrar)
 * 2. Dependency graph analysis (NEW)
 * 3. Dependency validation (NEW)
 * 4. Safe instantiation order computation (NEW)
 * 5. Instantiation in deterministic order (modified)
 * 6. Post-registration validation (NEW)
 *
 * @param container The active Katalyst container
 * @param beanEngine The installed bean engine that owns native registration
 * @param scanPackages Packages to scan for components
 */
class ComponentRegistrationOrchestrator(
    private val container: KatalystContainer,
    private val beanEngine: KatalystBeanEngine,
    private val scanPackages: Array<String>,
    /**
     * Ids of the features enabled for this boot, used to warn when implementations of an
     * extension point are discovered but the feature that would execute them is switched off.
     */
    private val enabledFeatureIds: Set<String> = emptySet(),
) {

    /**
     * Cache for discovered config types to avoid redundant classpath scanning.
     * Discovery is expensive (reflection + bytecode scanning), so we cache results.
     */
    private var aotPlan: LoadedPlan? = null
    private var cachedConfigTypes: Set<KClass<*>>? = null

    /**
     * The single classpath scan of this boot, shared by component, config, table and route
     * discovery. Built at the start of [registerAllWithValidation] and released when it ends;
     * null outside that window, in which case each discovery step scans on its own as before.
     */
    private var classpathIndex: BootClasspathIndex? = null

    private fun newRegistrar(): AutoBindingRegistrar =
        AutoBindingRegistrar(container, beanEngine, scanPackages).also { it.classpathIndex = classpathIndex }

    /**
     * Executes the complete enhanced component registration process.
     *
     * Runs all phases in sequence, failing fast if validation errors are detected.
     *
     * @throws FatalDependencyValidationException if validation fails
     */
    fun registerAllWithValidation() = registerAllWithValidation(emptySet())

    internal fun registerAllWithValidation(availableTypes: Set<KClass<*>>) {
        classpathIndex = StartupPhaseTimer.measure(StartupPhaseTimer.CLASSPATH_INDEX) {
            BootClasspathIndex.build(scanPackages.filter { it.isNotBlank() })
        }
        try {
            registerAllWithValidationInternal(availableTypes)
        } finally {
            // Release the scan: no discovery step runs after this point, and nothing keeps it reachable.
            classpathIndex?.close()
            classpathIndex = null
        }
    }

    internal fun registerPlan(plan: LoadedPlan, availableTypes: Set<KClass<*>>) {
        StartupPhaseTimer.measure("aot-preflight") { plan.preflight(container, availableTypes) }
        aotPlan = plan
        try {
            StartupPhaseTimer.measure("aot-register", count = { plan.data.components.size }) {
                ExtensionPoints.all.forEach {
                    warnIfFeatureDisabled(it, plan.data.categories[it.id].orEmpty().size)
                }
                cachedConfigTypes = plan.data.configs.mapTo(linkedSetOf(), plan::type)
                registerComponentsInOrder(plan.data.order.map(plan::type), DiscoverySnapshot(emptyMap()))
            }
        } finally {
            aotPlan = null
        }
    }

    internal fun inspectRuntimeDiscovery(): RuntimeDiscovery = BootClasspathIndex.build(
        scanPackages.filter { it.isNotBlank() },
    ).use { index ->
        classpathIndex = index
        try {
            val snapshot = discoverAllComponents()
            val configs = discoverAutomaticConfigTypes()
            val registrar = newRegistrar()
            RuntimeDiscovery(
                snapshot, configs, registrar.discoveredTableClasses(), registrar.discoveredRouteMethods(),
                BindingPlanBuilder(container, scanPackages).build(snapshot, configs).graph,
            )
        } finally {
            classpathIndex = null
        }
    }

    private fun registerAllWithValidationInternal(availableTypes: Set<KClass<*>>) {
        logger.info("Starting enhanced component registration process")

        // Phase 1: Discover components (using existing AutoBindingRegistrar)
        val discovered = StartupPhaseTimer.measure(
            StartupPhaseTimer.COMPONENT_DISCOVERY,
            count = { it.allTypes.size },
        ) { discoverAllComponents() }

        logger.info("✓ LIFECYCLE_COMPONENT_DISCOVERY complete: found {} components",
            discovered.allTypes.size)

        // Phase 2: Analyze dependencies
        val plan = buildBindingPlan(discovered, availableTypes)
        val graph = plan.graph

        logger.info("✓ LIFECYCLE_DEPENDENCY_ANALYSIS complete: graph has {} nodes, {} edges",
            graph.nodeCount(), graph.edgeCount())

        // Phase 3: Validate dependencies
        val validationReport = validateDependencies(graph)

        if (!validationReport.isValid) {
            logger.error("✗ LIFECYCLE_DEPENDENCY_VALIDATION failed: {} validation errors found",
                validationReport.totalErrorCount)

            val exception = FatalDependencyValidationException(
                validationErrors = validationReport.errors,
                discoveredTypes = discovered.asValidationMap()
            )
            throw exception
        }

        logger.info("✓ LIFECYCLE_DEPENDENCY_VALIDATION passed ({}ms)",
            validationReport.validationDurationMs)

        // Phase 4: Compute instantiation order
        val orderComputer = ComponentOrderComputer(graph)
        val order = try {
            orderComputer.computeOrder()
        } catch (e: IllegalStateException) {
            logger.error("✗ LIFECYCLE_INSTANTIATION_ORDER_COMPUTATION failed: {}", e.message)
            throw e
        }

        logger.info("✓ LIFECYCLE_INSTANTIATION_ORDER_COMPUTATION complete: order for {} components",
            order.size)

        // Debug: Show what's in the order
        logger.info("Component registration order:")
        order.forEachIndexed { index, type ->
            logger.info("  [{}] {}", index + 1, type.simpleName)
        }

        // Phase 5-6: Register components in order (integrated)
        registerComponentsInOrder(order, plan.discovery)

        logger.info("✓ LIFECYCLE_COMPONENT_REGISTRATION complete: all components registered and verified")
        logger.info("═".repeat(80))
        logger.info("✓ COMPONENT REGISTRATION COMPLETE")
        logger.info("═".repeat(80))
    }

    /**
     * Phase 1: Discovers all framework components using the existing registrar logic.
     *
     * @return Map of component type to set of discovered classes
     */
    private fun discoverAllComponents(): DiscoverySnapshot {
        logger.info("LIFECYCLE_COMPONENT_DISCOVERY starting")

        val builder = DiscoverySnapshotBuilder()
        val registrar = newRegistrar()

        // Discover each component type (methods are now internal - no reflection needed)
        // Lifecycle hooks are discovered as first-class categories: implementing
        // StartupHook/ReadyHook/ShutdownHook alone is enough to be validated and constructor-injected,
        // without also having to implement Component/Service.
        ExtensionPoints.all.forEach { extensionPoint ->
            val types = registrar.discoverConcreteTypes(extensionPoint.type.java)
            builder.category(extensionPoint.id, types.map { it.kotlin }.toSet())
            logger.debug("Discovered {} {}", types.size, extensionPoint.id)
            warnIfFeatureDisabled(extensionPoint, types.size)
        }

        return builder.build()
    }

    /**
     * Phase 2: Analyzes component dependencies and builds a dependency graph.
     *
     * @param discovered Map of discovered component types
     * @return Dependency graph with all nodes and edges
     */
    private fun buildBindingPlan(discovered: DiscoverySnapshot, availableTypes: Set<KClass<*>>): BindingPlan {
        logger.info("LIFECYCLE_DEPENDENCY_ANALYSIS starting")

        // Pre-discover automatic config types so they can be included in dependency analysis
        // This ensures the validator knows these types will be available
        val automaticConfigTypes = discoverAutomaticConfigTypes()

        val plan = BindingPlanBuilder(container, scanPackages)
            .build(discovered, automaticConfigTypes + availableTypes)

        logger.debug("Graph nodes: {}, edges: {}, secondary bindings: {}",
            plan.graph.nodeCount(), plan.graph.edgeCount(), plan.graph.secondaryTypeBindings.size)

        return plan
    }

    /**
     * Phase 3: Validates dependencies for errors.
     *
     * @param graph The dependency graph to validate
     * @return Validation report with all errors found
     */
    private fun validateDependencies(
        graph: io.github.darkryh.katalyst.di.analysis.DependencyGraph
    ): io.github.darkryh.katalyst.di.error.ValidationReport {
        logger.info("LIFECYCLE_DEPENDENCY_VALIDATION starting")

        val validator = DependencyValidator(graph)

        val report = validator.validateAll()

        if (!report.isValid) {
            logger.debug("Validation found {} errors:", report.totalErrorCount)
            report.errors.forEachIndexed { index, error ->
                logger.debug("[{}] {} - {}", index + 1, error::class.simpleName, error.message)
            }
        }

        return report
    }

    /**
     * Phase 5-6: Registers components in the computed order and verifies registration.
     *
     * Note: The order excludes migrations (different lifecycle).
     * Migrations are registered AFTER all non-migration components.
     *
     * @param order The computed instantiation order (excluding migrations)
     * @param discovered The originally discovered components
     */
    private fun registerComponentsInOrder(
        order: List<KClass<*>>,
        discovered: DiscoverySnapshot
    ) {
        logger.info("LIFECYCLE_CONFIG_AUTO_REGISTRATION starting")

        // Load and register automatic configurations BEFORE registering components
        // This ensures components can have their config dependencies injected
        try {
            registerAutomaticConfigurations()
        } catch (e: Exception) {
            logger.error("Failed to load automatic configurations: {}", e.message)
            logger.debug("Full error during automatic config loading", e)
            throw e  // Fail-fast for configuration errors
        }

        logger.info("LIFECYCLE_COMPONENT_INSTANTIATION starting")

        val registrar = newRegistrar()
        val allRegisteredComponents = mutableListOf<KClass<*>>()
        val instantiationTimer = PhaseAccumulator(StartupPhaseTimer.INSTANTIATION)

        // Register non-migration components in order
        logger.info("Registering {} non-migration components in topological order", order.size)
        registerComponentsInLoop(
            components = order,
            registrar = registrar,
            discovered = discovered,
            label = "",
            useDebugLogging = false,
            instantiationTimer = instantiationTimer
        )
        allRegisteredComponents.addAll(order)

        // Extension points declared AFTER_COMPONENTS were excluded from the topological sort
        // (they have their own lifecycle) but still need registering.
        val deferred = ExtensionPoints.all
            .filter { it.registrationPhase == RegistrationPhase.AFTER_COMPONENTS }
        val plan = aotPlan
        val migrations = if (plan == null) deferred.flatMap { discovered.types(it.id) }.distinct()
        else deferred.flatMap { plan.data.categories[it.id].orEmpty() }.distinct().map(plan::type)
        if (migrations.isNotEmpty()) {
            logger.info("Registering {} migrations after service components", migrations.size)
            registerComponentsInLoop(
                components = migrations,
                registrar = registrar,
                discovered = discovered,
                label = "migration",
                useDebugLogging = true,
                instantiationTimer = instantiationTimer
            )
            allRegisteredComponents.addAll(migrations)
        }
        instantiationTimer.flush()

        logger.info("LIFECYCLE_DATABASE_TABLE_REGISTRATION starting")

        // Register Exposed table implementations for schema creation
        // Tables must be registered before route discovery so they're available during Phase 4
        registerDatabaseTables(registrar)

        logger.info("LIFECYCLE_POST_REGISTRATION_VERIFICATION starting")

        // If we got here without exceptions, all components were successfully registered
        // The registerInstance method would have thrown an exception if registration failed
        logger.info("✓ All {} components registered successfully (including {} migrations)",
            allRegisteredComponents.size, migrations.size)

        // IMPORTANT: Register route functions discovered from packages
        // These are auto-discovered functions like authRoutes(), userRoutes(), etc.
        // They MUST be registered after regular components so services are available for injection
        logger.info("LIFECYCLE_ROUTE_DISCOVERY_REGISTRATION starting")

        // Register route functions discovered from packages
        try {
            if (plan == null) registrar.registerRouteFunctions() else registrar.registerPlannedRoutes(plan)
            logger.info("✓ Route functions discovered and registered")
        } catch (e: Exception) {
            logger.warn("Could not register route functions: {}", e.message)
            // Don't fail - routes are optional
        }
    }

    /**
     * Phase 6: Discovers, binds, and registers annotated/code configuration types.
     *
     * This phase:
     * 1. Discovers all bindable configuration types (via [io.github.darkryh.katalyst.config.provider.ConfigBinder])
     *    — classes annotated with `@ConfigPrefix` and `ConfigBinding` implementors.
     * 2. Binds each configuration from the active ConfigProvider (data-class `init {}` validation runs).
     * 3. Registers each bound instance as a singleton in the active container.
     *
     * This phase runs after ConfigProvider is available (from DI modules) but before
     * component instantiation, so components can receive configurations through constructor injection.
     *
     * Failure to bind a configuration is fatal - the application will not start.
     * This ensures configuration errors are caught immediately at startup.
     *
     * @throws Exception if configuration binding fails
     */
    private fun registerAutomaticConfigurations() {
        logger.info("Discovering configuration types...")

        try {
            // Discover config types FIRST to know if we need ConfigProvider
            val configTypes = discoverConfigTypesReflectively()

            if (configTypes.isEmpty()) {
                logger.debug("No configuration types discovered")
                return
            }

            logger.info("Discovered {} configuration type(s)", configTypes.size)

            // Now check if ConfigProvider is available - FAIL FAST if not
            val configProvider = container.getOrNull<ConfigProvider>()
            if (configProvider == null) {
                throw KatalystDIException(
                    buildString {
                        appendLine("ConfigProvider is required but not available!")
                        appendLine()
                        appendLine("Found ${configTypes.size} configuration type(s) requiring ConfigProvider:")
                        configTypes.forEach { configType ->
                            appendLine("  - ${configType.simpleName}")
                        }
                        appendLine()
                        appendLine("Add enableYamlConfiguration() to your katalystApplication block:")
                        appendLine()
                        appendLine("  katalystApplication(args) {")
                        appendLine("      enableYamlConfiguration()  // Required for automatic config loading")
                        appendLine("      scanPackages(\"your.app.package\")")
                        appendLine("      // ... other configuration")
                        appendLine("  }")
                    }
                )
            }

            // Bind every configuration (fail-fast inside ConfigBinder.bindAll). Reuse the types
            // discovered above instead of re-scanning the classpath inside ConfigBinder.
            val plan = aotPlan
            val configs = StartupPhaseTimer.measure("config-binding", count = { it.size }) {
                if (plan == null) bindAllReflectively(configProvider, configTypes) else bindPlannedConfigurations(plan, configProvider)
            }

            // Register each bound instance by its type.
            val registrar = newRegistrar()
            configs.forEach { (configType, instance) ->
                try {
                    registrar.registerInstance(instance, configType, emptyList())
                    logger.info("✓ Registered {} configuration", configType.simpleName)
                } catch (e: Exception) {
                    logger.error("Failed to register {} in container: {}", configType.simpleName, e.message)
                    throw e
                }
            }

            logger.info("✓ All {} configuration(s) bound and registered", configs.size)
        } catch (e: KatalystDIException) {
            // Re-throw DI exceptions as-is (includes FatalDependencyValidationException)
            throw e
        } catch (e: Exception) {
            logger.error("Error during configuration binding: {}", e.message)
            logger.debug("Full error during config binding", e)
            throw e
        }
    }

    /**
     * Phase 6b: Discovers and registers Exposed table implementations for database schema creation.
     *
     * @param registrar The AutoBindingRegistrar instance
     */
    private fun registerDatabaseTables(registrar: AutoBindingRegistrar) {
        logger.info("Discovering Exposed table implementations...")

        try {
            val plan = aotPlan
            if (plan == null) registrar.registerTables() else registrar.registerPlannedTables(plan)
            logger.info("✓ Database table discovery and registration completed")
        } catch (e: Exception) {
            logger.error("Error during table discovery and registration: {}", e.message)
            throw KatalystDIException("Database table discovery and registration failed", e)
        }
    }

    /**
     * Warns when an extension point has implementations on the classpath but the feature that
     * would execute them is not enabled.
     *
     * This is the mirror image of issue #16: there, migrations were discovered and silently
     * never executed. Discovering implementations and then doing nothing with them is always
     * worth a warning — it is never what the author intended.
     */
    private fun warnIfFeatureDisabled(extensionPoint: ExtensionPoint, discoveredCount: Int) {
        if (discoveredCount == 0) return
        val featureId = extensionPoint.featureId ?: return
        if (featureId in enabledFeatureIds) return

        logger.warn(
            "Found {} {} but the '{}' feature is not enabled - they will never run. Enable it with: {}",
            discoveredCount,
            extensionPoint.id,
            featureId,
            extensionPoint.enableHint ?: "features { feature($featureId) }"
        )
    }

    /**
     * Order in which a discovered type is matched to its base class.
     *
     * A class can legitimately land in several categories at once — a `Service` that is also
     * a `StartupHook`, for instance. The first match wins, so lifecycle hooks are checked
     * last and such a class keeps its richer base class. Its hook side is registered
     * regardless, by [AutoBindingRegistrar.registerInstance].
     */
    private val baseClassResolutionOrder: List<ExtensionPoint> =
        DiscoveryRules.baseClassOrder.map { checkNotNull(ExtensionPoints.forId(it)) }

    /**
     * Registers a single component using the existing registrar logic.
     *
     * @param registrar The AutoBindingRegistrar instance
     * @param componentType The type to register
     * @param discovered The discovered types
     */
    private fun registerComponentOfType(
        registrar: AutoBindingRegistrar,
        componentType: KClass<*>,
        discovered: DiscoverySnapshot,
        instantiationTimer: PhaseAccumulator? = null
    ) {
        // Determine which base class this component implements.
        // Hook categories are checked last so a type that is both a Component/Service and a
        // lifecycle hook keeps its richer base class; registerInstance registers the hook
        // side regardless, via its `is StartupHook` / `is ReadyHook` / `is ShutdownHook` checks.
        val plan = aotPlan
        val plannedComponent = plan?.components?.getValue(componentType.java.name)
        val baseClass = if (plannedComponent == null) {
            baseClassResolutionOrder.firstOrNull { componentType in discovered.types(it.id) }?.type ?: run {
                logger.warn("Unknown component type: {}", componentType.simpleName)
                return
            }
        } else null

        try {
            val construct = {
                val instance = plannedComponent?.let { plan.newInstance(it, container) }
                    ?: registrar.instantiate(componentType)
                // The linker already ran the same superset test as the runtime pre-filter over the class
                // hierarchy, so a component it ruled out skips the scan entirely.
                instance.also { if (plannedComponent?.injectProperties != false) registrar.injectWellKnownProperties(it) }
            }
            val instance = instantiationTimer?.time(construct) ?: construct()
            val secondaryTypes = plannedComponent?.aliases?.map { plan.type(it) }
                ?: registrar.computeSecondaryTypes(componentType, checkNotNull(baseClass))
            registrar.registerInstance(instance, componentType, secondaryTypes)

            // Register in feature-specific registries
            when (instance) {
                is Service -> ServiceRegistry.register(instance)
                is EventHandler<*> -> GlobalEventHandlerRegistry.register(instance)
                is KtorModule -> KtorModuleRegistry.register(instance)
            }
        } catch (e: Exception) {
            logger.error("Failed to register component {}: {}", componentType.simpleName, e.message)
            throw e
        }
    }

    /**
     * Helper: Registers components in a loop with consistent error handling and logging.
     *
     * @param components Components to register (in order)
     * @param registrar The AutoBindingRegistrar instance
     * @param discovered Map of discovered component types
     * @param label Label for logging (e.g., "", "migration")
     * @param useDebugLogging Whether to use debug level (true) or info level (false)
     */
    private fun registerComponentsInLoop(
        components: List<KClass<*>>,
        registrar: AutoBindingRegistrar,
        discovered: DiscoverySnapshot,
        label: String = "",
        useDebugLogging: Boolean = false,
        instantiationTimer: PhaseAccumulator? = null
    ) {
        val logMessage = if (label.isEmpty()) "Registering" else "Registering $label"
        components.forEachIndexed { index, componentType ->
            try {
                val progressMessage = "[${ index + 1}/${ components.size}] $logMessage {}"
                if (useDebugLogging) {
                    logger.debug(progressMessage, componentType.simpleName)
                } else {
                    logger.info(progressMessage, componentType.simpleName)
                }

                registerComponentOfType(registrar, componentType, discovered, instantiationTimer)

                val successMessage = "✓ $logMessage {}"
                if (useDebugLogging) {
                    logger.debug(successMessage, componentType.simpleName)
                } else {
                    logger.info(successMessage, componentType.simpleName)
                }
            } catch (e: Exception) {
                logger.error("✗ Failed to $logMessage {} - {}", componentType.simpleName, e.message)
                throw e
            }
        }
    }

    /**
     * Pre-discover configuration types before validation.
     *
     * This scans for all bindable configuration types (via ConfigBinder). These types are
     * then marked as "will be available" in the dependency graph during validation,
     * preventing "missing dependency" errors for configs that will be registered during
     * Phase 6a.
     *
     * @return Set of KClass types that will be registered as configurations
     */
    private fun discoverAutomaticConfigTypes(): Set<KClass<*>> {
        if (scanPackages.isEmpty()) {
            return emptySet()
        }

        val configTypes = discoverConfigTypesReflectively()
        if (configTypes.isNotEmpty()) {
            logger.debug("Pre-discovered {} configuration types", configTypes.size)
        }
        return configTypes
    }

    /**
     * Helper: Discovers configuration types via reflection.
     *
     * Uses reflection to call `ConfigBinder.discoverConfigTypes()` because ConfigBinder is in a
     * different module (katalyst-config-provider) which may not be on the classpath.
     *
     * Results are cached to avoid redundant classpath scanning (discovery is called in both
     * Phase 2 for pre-discovery and Phase 5a for actual binding).
     *
     * @return Set of config types, or empty set if config-provider is absent / discovery fails
     */
    private fun discoverConfigTypesReflectively(): Set<KClass<*>> {
        // Return cached result if available
        cachedConfigTypes?.let {
            logger.debug("Using cached config types ({} types)", it.size)
            return it
        }

        val configDiscoveryStart = System.nanoTime()
        val types = try {
            val binderClass = Class.forName(
                "io.github.darkryh.katalyst.config.provider.ConfigBinder"
            )

            val instanceField = binderClass.getDeclaredField("INSTANCE")
            instanceField.isAccessible = true
            val binderInstance = instanceField.get(null)

            // The shared index is only valid for the exact (non-blank) package list it was built for;
            // ConfigBinder receives the raw array, so any blank entry keeps the self-scanning path.
            val index = classpathIndex?.takeIf { !it.isClosed && scanPackages.all { pkg -> pkg.isNotBlank() } }
            val indexedDiscover = index?.let {
                runCatching {
                    binderClass.getDeclaredMethod(
                        "discoverConfigTypes",
                        Array<String>::class.java,
                        BootClasspathIndex::class.java
                    ).apply { isAccessible = true }
                }.getOrNull()
            }

            @Suppress("UNCHECKED_CAST")
            if (indexedDiscover != null) {
                indexedDiscover.invoke(binderInstance, scanPackages, index) as Set<KClass<*>>
            } else {
                val discoverMethod = binderClass.getDeclaredMethod(
                    "discoverConfigTypes",
                    Array<String>::class.java
                ).apply { isAccessible = true }
                discoverMethod.invoke(binderInstance, scanPackages) as Set<KClass<*>>
            }
        } catch (_: ClassNotFoundException) {
            logger.debug("ConfigBinder not found - automatic config binding disabled")
            emptySet()
        } catch (e: Exception) {
            logger.warn("Error discovering configuration types", e)
            throw KatalystDIException("Configuration type discovery failed", e)
        }

        StartupPhaseTimer.record(
            StartupPhaseTimer.CONFIG_DISCOVERY,
            System.nanoTime() - configDiscoveryStart,
            types.size,
        )

        // Cache the result
        cachedConfigTypes = types
        return types
    }

    /**
     * The AOT counterpart of `ConfigBinder.bindAll`: same order, same log lines and the same failure wrapping, but a
     * type with a generated binder is bound by direct calls. A type the linker left to `ConfigBinder` (a constructor
     * shape it could not call, an unsupported parameter) is bound reflectively here, one type at a time.
     */
    private fun bindPlannedConfigurations(plan: LoadedPlan, provider: ConfigProvider): Map<KClass<*>, Any> {
        if (plan.data.configs.isEmpty()) return emptyMap()
        val binderLog = LoggerFactory.getLogger("io.github.darkryh.katalyst.config.provider.ConfigBinder")
        binderLog.info("Discovered {} configuration type(s)", plan.data.configs.size)
        val generated = plan.configBinders
        val result = LinkedHashMap<KClass<*>, Any>()
        plan.data.configs.forEachIndexed { index, name ->
            val type = plan.type(name)
            try {
                val site = plan.data.configBinders[index]
                result[type] = if (site != PlanFormat.NO_CALL_SITE) {
                    checkNotNull(generated).bind(site, provider)
                } else {
                    bindOneReflectively(type, provider)
                }
                binderLog.debug("Bound configuration {}", type.simpleName)
            } catch (e: Exception) {
                throw ConfigException("Failed to bind configuration ${type.simpleName}: ${e.message}", e)
            }
        }
        return result
    }

    private fun bindOneReflectively(type: KClass<*>, provider: ConfigProvider): Any {
        val binderClass = Class.forName("io.github.darkryh.katalyst.config.provider.ConfigBinder")
        val binder = binderClass.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
        val isBinding = Class.forName("io.github.darkryh.katalyst.config.provider.ConfigBinding").isAssignableFrom(type.java)
        val method = binderClass.getDeclaredMethod(
            if (isBinding) "bindBinding" else "bind", KClass::class.java, ConfigProvider::class.java,
        ).apply { isAccessible = true }
        return try {
            method.invoke(binder, type, provider)
        } catch (error: InvocationTargetException) {
            throw error.targetException ?: error
        }
    }

    /**
     * Helper: Binds all configuration types via reflection.
     *
     * Uses reflection to call `ConfigBinder.bindAll()` because ConfigBinder is in a different
     * module (katalyst-config-provider) which may not be on the classpath.
     *
     * Takes the already-discovered [types] (see [discoverConfigTypesReflectively]) and calls the
     * `bindAll(Set<KClass<*>>, ConfigProvider)` overload so ConfigBinder reuses them instead of
     * re-running its own classpath/Reflections scan - discovery happens exactly once per startup.
     *
     * @return Map of config type to bound instance
     */
    private fun bindAllReflectively(provider: ConfigProvider, types: Set<KClass<*>>): Map<KClass<*>, Any> {
        val binderClass = Class.forName(
            "io.github.darkryh.katalyst.config.provider.ConfigBinder"
        )

        val instanceField = binderClass.getDeclaredField("INSTANCE")
        instanceField.isAccessible = true
        val binderInstance = instanceField.get(null)

        val bindAllMethod = binderClass.getDeclaredMethod(
            "bindAll",
            Set::class.java,
            ConfigProvider::class.java
        ).apply { isAccessible = true }

        @Suppress("UNCHECKED_CAST")
        return try {
            bindAllMethod.invoke(binderInstance, types, provider) as Map<KClass<*>, Any>
        } catch (error: InvocationTargetException) {
            // `Method.invoke` wraps whatever ConfigBinder.bindAll threw. The wrapper's own message
            // is null, so without unwrapping the caller's `catch (e: KatalystDIException)` branch
            // is missed and the generic handler logs "Error during configuration binding: null"
            // while the real reason - the config class that rejected a value - never appears.
            throw error.targetException ?: error
        }
    }
}
