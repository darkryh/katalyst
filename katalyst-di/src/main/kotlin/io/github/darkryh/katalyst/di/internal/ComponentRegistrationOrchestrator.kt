package io.github.darkryh.katalyst.di.internal

import io.github.darkryh.katalyst.di.aot.LinkedMembers
import io.github.darkryh.katalyst.di.aot.LoadedPlan
import io.github.darkryh.katalyst.di.aot.invokeExactConstructor
import io.github.darkryh.katalyst.di.aot.validateLinkedDependencies
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import io.github.darkryh.katalyst.config.provider.ConfigAot
import io.github.darkryh.katalyst.core.component.Service
import io.github.darkryh.katalyst.core.config.ConfigException
import io.github.darkryh.katalyst.core.config.ConfigProvider
import io.github.darkryh.katalyst.core.di.KatalystContainer
import io.github.darkryh.katalyst.core.di.getOrNull
import io.github.darkryh.katalyst.core.startup.PhaseAccumulator
import io.github.darkryh.katalyst.core.startup.StartupPhaseTimer
import io.github.darkryh.katalyst.di.exception.KatalystDIException
import io.github.darkryh.katalyst.di.feature.KatalystBeanEngine
import io.github.darkryh.katalyst.events.EventHandler
import io.github.darkryh.katalyst.di.extension.ExtensionPoint
import io.github.darkryh.katalyst.di.extension.ExtensionPoints
import io.github.darkryh.katalyst.di.extension.RegistrationPhase
import io.github.darkryh.katalyst.events.bus.GlobalEventHandlerRegistry
import io.github.darkryh.katalyst.ktor.KtorModule
import org.slf4j.LoggerFactory
import kotlin.reflect.KClass

private val logger = LoggerFactory.getLogger("ComponentRegistrationOrchestrator")

/**
 * Registers the components of a boot plan.
 *
 * Discovery, dependency analysis and the instantiation order were decided when the application was
 * built; the orchestrator verifies that the plan's dependencies can be satisfied by the live
 * container, then:
 * 1. binds and registers the plan's configuration types,
 * 2. instantiates every component in the plan's order, then the deferred extension points (migrations),
 * 3. instantiates and registers the plan's tables,
 * 4. installs the plan's route functions.
 *
 * @param container The active Katalyst container
 * @param beanEngine The installed bean engine that owns native registration
 */
class ComponentRegistrationOrchestrator(
    private val container: KatalystContainer,
    private val beanEngine: KatalystBeanEngine,
    /**
     * Ids of the features enabled for this boot, used to warn when implementations of an
     * extension point are in the plan but the feature that would execute them is switched off.
     */
    private val enabledFeatureIds: Set<String> = emptySet(),
) {

    private fun newRegistrar(): AutoBindingRegistrar = AutoBindingRegistrar(container, beanEngine)

    /**
     * Registers everything [plan] selected.
     *
     * @param availableTypes types the surrounding bootstrap binds outside the plan (persistence contracts)
     * @throws io.github.darkryh.katalyst.di.exception.FatalDependencyValidationException if a dependency
     *   of the plan cannot be satisfied by the container
     */
    internal fun registerPlan(plan: LoadedPlan, availableTypes: Set<KClass<*>>) {
        val validationStart = System.nanoTime()
        var errors = emptyList<io.github.darkryh.katalyst.di.error.ValidationError>()
        try {
            StartupPhaseTimer.measure("aot-preflight") { plan.validateLinkedDependencies(container, availableTypes) }
        } catch (failure: io.github.darkryh.katalyst.di.exception.FatalDependencyValidationException) {
            errors = failure.validationErrors
            throw failure
        } finally {
            io.github.darkryh.katalyst.di.aot.BootstrapInventory.recordValidation(
                (System.nanoTime() - validationStart) / 1_000_000, errors,
            )
        }
        val members = LinkedMembers(plan)
        StartupPhaseTimer.measure("aot-register", count = { plan.data.components.size }) {
            ExtensionPoints.all.forEach {
                warnIfFeatureDisabled(it, plan.data.categories[it.id].orEmpty().size)
            }
            registerComponentsInOrder(plan, members)
        }
    }

    /**
     * Registers configurations, components, migrations, tables and routes of [plan], in that order.
     *
     * The order excludes the deferred extension points (migrations): they have a different lifecycle and
     * are registered after every other component.
     */
    private fun registerComponentsInOrder(plan: LoadedPlan, members: LinkedMembers) {
        val order = plan.data.order.map(plan::type)
        logger.info("LIFECYCLE_CONFIG_AUTO_REGISTRATION starting")

        // Bind and register configurations BEFORE components so they can be injected into constructors.
        try {
            registerAutomaticConfigurations(plan)
        } catch (e: Exception) {
            io.github.darkryh.katalyst.di.aot.BootstrapInventory.recordBindingFailure(e)
            logger.error("Failed to load automatic configurations: {}", e.message)
            logger.debug("Full error during automatic config loading", e)
            throw e  // Fail-fast for configuration errors
        }

        logger.info("LIFECYCLE_COMPONENT_INSTANTIATION starting")

        val registrar = newRegistrar()
        val allRegisteredComponents = mutableListOf<KClass<*>>()
        val instantiationTimer = PhaseAccumulator(StartupPhaseTimer.INSTANTIATION)

        logger.info("Registering {} non-migration components in topological order", order.size)
        registerComponentsInLoop(
            components = order,
            registrar = registrar,
            plan = plan,
            members = members,
            label = "",
            useDebugLogging = false,
            instantiationTimer = instantiationTimer,
        )
        allRegisteredComponents.addAll(order)

        // Extension points declared AFTER_COMPONENTS are not part of the plan's order (they have their
        // own lifecycle) but still need registering.
        val deferred = ExtensionPoints.all
            .filter { it.registrationPhase == RegistrationPhase.AFTER_COMPONENTS }
        val migrations = deferred.flatMap { plan.data.categories[it.id].orEmpty() }.distinct().map(plan::type)
        if (migrations.isNotEmpty()) {
            logger.info("Registering {} migrations after service components", migrations.size)
            registerComponentsInLoop(
                components = migrations,
                registrar = registrar,
                plan = plan,
                members = members,
                label = "migration",
                useDebugLogging = true,
                instantiationTimer = instantiationTimer,
            )
            allRegisteredComponents.addAll(migrations)
        }
        instantiationTimer.flush()

        logger.info("LIFECYCLE_DATABASE_TABLE_REGISTRATION starting")

        // Tables must be registered before routes so they are available when the routes install.
        registerDatabaseTables(registrar, plan)

        logger.info("LIFECYCLE_POST_REGISTRATION_VERIFICATION starting")

        // If we got here without exceptions, all components were successfully registered
        // The registerInstance method would have thrown an exception if registration failed
        logger.info("✓ All {} components registered successfully (including {} migrations)",
            allRegisteredComponents.size, migrations.size)

        // Route functions install after regular components so services are available for injection.
        logger.info("LIFECYCLE_ROUTE_DISCOVERY_REGISTRATION starting")
        registrar.registerPlannedRoutes(plan, members)
        logger.info("✓ Route functions discovered and registered")
    }

    /**
     * Binds and registers the plan's configuration types.
     *
     * Each configuration is bound from the active ConfigProvider by the binder generated at build time
     * (data-class `init {}` validation runs), then registered as a singleton in the active container.
     * This phase runs before component instantiation, so components receive configurations through
     * constructor injection.
     *
     * Failure to bind a configuration is fatal - the application will not start.
     * This ensures configuration errors are caught immediately at startup.
     *
     * @throws Exception if configuration binding fails
     */
    private fun registerAutomaticConfigurations(plan: LoadedPlan) {
        try {
            val configTypes = plan.data.configs.mapTo(linkedSetOf(), plan::type)

            if (configTypes.isEmpty()) {
                logger.debug("No configuration types in the plan")
                return
            }

            logger.info("Discovered {} configuration type(s)", configTypes.size)

            // ConfigProvider is required once there is something to bind - FAIL FAST if not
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

            val configs = StartupPhaseTimer.measure("config-binding", count = { it.size }) {
                ConfigAot.withBindingPhase(configProvider) { bindPlannedConfigurations(plan, configProvider) }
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
     * Instantiates and registers the plan's Exposed tables for database schema creation.
     *
     * @param registrar The AutoBindingRegistrar instance
     */
    private fun registerDatabaseTables(registrar: AutoBindingRegistrar, plan: LoadedPlan) {
        logger.info("Registering Exposed table implementations...")

        try {
            registrar.registerPlannedTables(plan)
            logger.info("✓ Database table discovery and registration completed")
        } catch (e: Exception) {
            logger.error("Error during table discovery and registration: {}", e.message)
            throw KatalystDIException("Database table discovery and registration failed", e)
        }
    }

    /**
     * Warns when an extension point has implementations in the plan but the feature that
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

        val hint = extensionPoint.enableHint ?: "features { feature($featureId) }"
        logger.warn(
            "Found {} {} but the '{}' feature is not enabled - they will never run. Enable it with: {}",
            discoveredCount,
            extensionPoint.id,
            featureId,
            hint,
        )
        io.github.darkryh.katalyst.di.lifecycle.StartupWarnings.reportWarning(
            "Features", "Found $discoveredCount ${extensionPoint.id} without the enabled '$featureId' feature", hint,
        )
    }

    /**
     * Registers a single planned component: constructs it with the plan's call site, injects its
     * well-known properties, registers its bindings and adds it to the feature-specific registries.
     *
     * A class can legitimately land in several categories at once — a `Service` that is also
     * a `StartupHook`, for instance. Its hook side is registered regardless, by
     * [AutoBindingRegistrar.registerInstance].
     */
    private fun registerComponentOfType(
        registrar: AutoBindingRegistrar,
        componentType: KClass<*>,
        plan: LoadedPlan,
        members: LinkedMembers,
        instantiationTimer: PhaseAccumulator? = null
    ) {
        val plannedComponent = plan.components.getValue(componentType.java.name)

        try {
            val construct = {
                val instance = if (plannedComponent.factory == PlanFormat.NO_CALL_SITE) {
                    plan.invokeExactConstructor(plannedComponent, container)
                } else {
                    checkNotNull(plan.newInstance(plannedComponent, container))
                }
                if (plannedComponent.injectProperties) members.inject(instance, container)
                instance
            }
            val instance = instantiationTimer?.time(construct) ?: construct()
            registrar.registerInstance(instance, componentType, plannedComponent.aliases.map(plan::type))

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
     * @param label Label for logging (e.g., "", "migration")
     * @param useDebugLogging Whether to use debug level (true) or info level (false)
     */
    private fun registerComponentsInLoop(
        components: List<KClass<*>>,
        registrar: AutoBindingRegistrar,
        plan: LoadedPlan,
        members: LinkedMembers,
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

                registerComponentOfType(registrar, componentType, plan, members, instantiationTimer)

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
     * Binds configurations in linked discovery order and wraps failures with the configuration type.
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
                check(site != PlanFormat.NO_CALL_SITE) { "Missing generated configuration binder for $name" }
                result[type] = checkNotNull(generated).bind(site, provider)
                binderLog.debug("Bound configuration {}", type.simpleName)
            } catch (e: Exception) {
                throw ConfigException("Failed to bind configuration ${type.simpleName}: ${e.message}", e)
            }
        }
        return result
    }
}
