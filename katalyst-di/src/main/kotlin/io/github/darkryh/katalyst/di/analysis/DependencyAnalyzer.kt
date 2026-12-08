package io.github.darkryh.katalyst.di.analysis

import io.github.darkryh.katalyst.core.component.Component
import io.github.darkryh.katalyst.core.component.Service
import io.github.darkryh.katalyst.core.di.KatalystContainer
import io.github.darkryh.katalyst.transactions.manager.DatabaseTransactionManager
import io.github.darkryh.katalyst.di.injection.internal.parseDependencyRequest
import io.github.darkryh.katalyst.repositories.CrudRepository
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import kotlin.reflect.KClass
import kotlin.reflect.KMutableProperty1
import kotlin.reflect.full.memberProperties
import io.github.darkryh.katalyst.di.internal.constructionPlanOf
import io.github.darkryh.katalyst.di.internal.mayDeclareWellKnownProperty
import kotlin.reflect.jvm.jvmErasure

private val logger = LoggerFactory.getLogger("DependencyAnalyzer")

/**
 * Analyzes component dependencies and builds a dependency graph.
 *
 * This analyzer:
 * 1. Extracts constructor dependencies from discovered components
 * 2. Extracts well-known property dependencies (DatabaseTransactionManager, SchedulerService)
 * 3. Computes secondary type bindings (interfaces implemented by components)
 * 4. Checks the active container for available types (from features)
 * 5. Includes additional types that will be available (like automatic configs)
 * 6. Builds a complete dependency graph with resolvability information
 *
 * @param discoveredTypes All discovered component types organized by base type
 * @param container The active Katalyst container
 * @param scanPackages Array of packages that were scanned
 * @param additionalAvailableTypes Additional types that will be available (e.g., automatic configs)
 */
class DependencyAnalyzer(
    private val discoveredTypes: Map<String, Set<KClass<*>>>,
    private val container: KatalystContainer,
    private val scanPackages: Array<String>,
    private val additionalAvailableTypes: Set<KClass<*>> = emptySet()
) {
    private val optionalPlatformTypes: Set<KClass<*>> by lazy {
        KnownPlatformTypes.loadOptionalFeatureContracts(logger)
    }

    /**
     * Class type for SchedulerService if available (lazy loaded).
     * This is used for well-known property injection detection.
     */
    private val schedulerServiceKClass: KClass<*>? by lazy { KnownPlatformTypes.schedulerServiceKClassOrNull() }

    /**
     * Builds the complete dependency graph from all discovered types.
     *
     * @return Complete dependency graph with all nodes, edges, and bindings
     */
    fun buildGraph(): DependencyGraph {
        logger.info("Building dependency graph from discovered types")

        val allDiscoveredTypes = discoveredTypes.values.flatten().toSet()
        val nodes = mutableMapOf<KClass<*>, ComponentNode>()
        val edges = mutableMapOf<KClass<*>, Set<KClass<*>>>()
        val secondaryTypeBindings = mutableMapOf<KClass<*>, MutableSet<KClass<*>>>()

        // Get types already in the container (from features) and include additional available types
        // (e.g., configurations that will be registered in Phase 6a)
        val containerProvidedTypes = getContainerProvidedTypes() + additionalAvailableTypes

        logger.debug("Container provides {} types (including {} additional available types)",
            containerProvidedTypes.size, additionalAvailableTypes.size)

        // Build nodes and extract dependencies for each component
        for (componentType in allDiscoveredTypes) {
            logger.debug("Analyzing component: {}", componentType.qualifiedName)

            // Extract all dependencies (constructor + properties)
            val dependencies = extractDependencies(componentType)

            logger.debug("  Found {} dependencies", dependencies.size)

            // Extract secondary types (interfaces this component implements)
            val secondaryTypes = computeSecondaryTypes(componentType)

            logger.debug("  Provides {} secondary types", secondaryTypes.size)

            // Register secondary type bindings
            secondaryTypes.forEach { secondary ->
                secondaryTypeBindings
                    .getOrPut(secondary) { mutableSetOf() }
                    .add(componentType)
            }

            // Check instantiability
            val isInstantiable = canBeInstantiated(componentType)
            if (!isInstantiable) {
                logger.debug("  WARNING: Component is not instantiable")
            }

            // Create node
            val node = ComponentNode(
                type = componentType,
                dependencies = dependencies,
                secondaryTypes = secondaryTypes,
                isDiscoverable = true,
                isInstantiable = isInstantiable
            )

            nodes[componentType] = node

            // Create edges for all dependencies
            val dependencyTypes = dependencies
                .filter { !it.isOptional && !it.isDeferred }  // Deferred dependencies do not block startup order
                .map { it.type }
                .toSet()

            edges[componentType] = dependencyTypes

            logger.debug("  Created edges to {} dependencies", dependencyTypes.size)
        }

        // Now resolve dependencies (check if they can be found in Koin or discovered)
        val finalNodes = mutableMapOf<KClass<*>, ComponentNode>()
        for ((type, node) in nodes) {
            val updatedDependencies = node.dependencies.map { dep ->
                val isResolvable = canResolveDependency(dep.type, nodes, secondaryTypeBindings, containerProvidedTypes)
                if (isResolvable) {
                    logger.debug("    Dependency {} is resolvable", dep.type.simpleName)
                } else {
                    logger.debug("    WARNING: Dependency {} cannot be resolved", dep.type.simpleName)
                }
                dep.copy(isResolvable = isResolvable)
            }

            finalNodes[type] = node.copy(dependencies = updatedDependencies)
        }

        val graph = DependencyGraph(
            nodes = finalNodes,
            edges = edges,
            secondaryTypeBindings = secondaryTypeBindings,
            koinProvidedTypes = containerProvidedTypes
        )

        logger.info("Dependency graph built: {} nodes, {} edges, {} secondary bindings",
            graph.nodeCount(), graph.edgeCount(), secondaryTypeBindings.size)

        return graph
    }

    /**
     * Extracts all dependencies for a component type.
     *
     * Includes:
     * 1. Constructor parameter dependencies
     * 2. Well-known mutable property dependencies
     *
     * @param type The component type to analyze
     * @return List of all dependencies
     */
    private fun extractDependencies(type: KClass<*>): List<Dependency> {
        val dependencies = mutableListOf<Dependency>()

        // Extract constructor dependencies
        dependencies.addAll(extractConstructorDependencies(type))

        // Extract well-known property dependencies
        dependencies.addAll(extractWellKnownPropertyDependencies(type))

        return dependencies
    }

    /**
     * Extracts constructor parameter dependencies.
     *
     * @param type The component type
     * @return List of constructor parameter dependencies
     */
    private fun extractConstructorDependencies(type: KClass<*>): List<Dependency> {
        val plan = constructionPlanOf(type)
        if (plan.constructor == null) return emptyList()

        // Only VALUE parameters, not receivers (the plan already filters them)
        return plan.valueParameters.map { param ->
            val request = parseDependencyRequest(param.type)
            Dependency(
                type = request.targetType,
                requestedType = request.requestedType,
                parameterName = param.name ?: "param",
                isOptional = param.isOptional,
                isDeferred = request.isDeferred,
                injectionMode = request.mode,
                qualifierName = param.qualifierName,
                source = DependencySource.CONSTRUCTOR
            )
        }
    }

    /**
     * Extracts well-known property dependencies.
     *
     * These are mutable properties that will be auto-injected:
     * - DatabaseTransactionManager
     * - SchedulerService (if available)
     *
     * @param type The component type
     * @return List of well-known property dependencies
     */
    private fun extractWellKnownPropertyDependencies(type: KClass<*>): List<Dependency> {
        val properties = mutableListOf<Dependency>()

        // Java-reflection pre-filter: skip kotlin-reflect entirely for classes that cannot declare
        // a well-known property.
        if (!mayDeclareWellKnownProperty(type.java)) return properties

        val mutableProps = type.memberProperties
            .filterIsInstance<KMutableProperty1<Any, Any?>>()

        mutableProps.forEach { property ->
            val propType = property.returnType.jvmErasure

            when {
                propType == DatabaseTransactionManager::class -> {
                    properties.add(Dependency(
                        type = DatabaseTransactionManager::class,
                        parameterName = property.name,
                        isOptional = true,  // May or may not use it
                        source = DependencySource.WELL_KNOWN_PROPERTY
                    ))
                }
                schedulerServiceKClass != null && propType == schedulerServiceKClass -> {
                    properties.add(Dependency(
                        type = schedulerServiceKClass!!,
                        parameterName = property.name,
                        isOptional = true,  // May or may not use it
                        source = DependencySource.WELL_KNOWN_PROPERTY
                    ))
                }
            }
        }

        return properties
    }

    /**
     * Checks if a type can be resolved from available sources.
     *
     * Resolution sources (in order):
     * 1. Try to get from the container directly (for framework and feature-provided types)
     * 2. Discovered component type
     * 3. Secondary type binding from another component
     * 4. Known feature types
     *
     * @param type The required type
     * @param discoveredComponents Map of discovered component types
     * @param secondaryBindings Secondary type binding registry
     * @param containerTypes Types known to be available from the container
     * @return true if type can be resolved
     */
    private fun canResolveDependency(
        type: KClass<*>,
        discoveredComponents: Map<KClass<*>, ComponentNode>,
        secondaryBindings: Map<KClass<*>, Set<KClass<*>>>,
        containerTypes: Set<KClass<*>>
    ): Boolean {
        // Special handling for known framework and feature types that will be registered
        // but might not be eager-loaded yet during validation.
        if (KnownPlatformTypes.isKnownPlatformType(type, optionalPlatformTypes)) {
            logger.debug("Type {} is a known framework/feature type, assuming it will be available", type.simpleName)
            return true
        }

        if (type in containerTypes) return true

        // Try to actually get it from the container - this catches feature and other types.
        try {
            if (container.contains(type)) {
                logger.debug("Type {} is available in the container", type.simpleName)
                return true
            }
        } catch (e: Exception) {
            logger.debug("Type {} not directly available in container: {}", type.simpleName, e.message)
        }

        if (type == KatalystContainer::class) {
            return true
        }

        // Check if it's a discovered component
        if (type in discoveredComponents) return true

        // Check if it's provided as secondary type binding
        if (type in secondaryBindings) return true

        return false
    }

    /**
     * Computes secondary type bindings for a component.
     *
     * Secondary types are interfaces implemented by the component (excluding base types).
     *
     * @param type The component type
     * @return List of secondary interface types
     */
    private fun computeSecondaryTypes(type: KClass<*>): List<KClass<*>> {
        val reserved = setOf(
            Any::class,
            Component::class,
            Service::class,
            CrudRepository::class,
            Comparable::class,
            Serializable::class
        )

        // Only interfaces survive the filter, and a class's directly declared interfaces are
        // exactly its interface supertypes, in declaration order, so the JVM's own list answers
        // this without kotlin-reflect loading the class's Kotlin metadata. The compiler also adds
        // synthetic marker interfaces (kotlin.jvm.internal.markers.KMappedMarker, KMutableList...)
        // to collection implementations; kotlin-reflect never reports them, so skip them.
        return type.java.interfaces
            .filter { !it.name.startsWith("kotlin.jvm.internal.markers.") }
            .map { it.kotlin }
            .filter { candidate ->
                candidate != type &&
                    candidate != Any::class &&
                    candidate !in reserved
            }
    }

    /**
     * Checks if a component type can be instantiated.
     *
     * Returns false if:
     * - The class is abstract
     * - The class is an interface
     * - There is no accessible constructor
     *
     * @param type The component type
     * @return true if the type can be instantiated
     */
    private fun canBeInstantiated(type: KClass<*>): Boolean {
        if (type.isAbstract || type.java.isInterface) return false

        return constructionPlanOf(type).constructor != null
    }

    /**
     * Gets all types currently available in the active container.
     *
     * These are types provided by feature modules and the core DI module.
     *
     * This method checks both:
     * 1. What's actually registered in the container
     * 2. What feature classes are available on the classpath
     *
     * The validation phase will definitively check if dependencies can be resolved.
     *
     * @return Set of types available in the container (best effort)
     */
    private fun getContainerProvidedTypes(): Set<KClass<*>> {
        val types = mutableSetOf<KClass<*>>()

        // Known platform contracts should be considered resolvable by analyzer design.
        types += KnownPlatformTypes.alwaysAvailableContracts
        types += optionalPlatformTypes
        types += KatalystContainer::class

        if (logger.isDebugEnabled) {
            logger.debug("Container provides {} types: {}", types.size, types.map { it.simpleName })
        }

        return types
    }
}
