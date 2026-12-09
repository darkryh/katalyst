package io.github.darkryh.katalyst.di.analysis

import io.github.darkryh.katalyst.discovery.model.DiscoveryRules
import io.github.darkryh.katalyst.di.extension.ExtensionPoints

import org.slf4j.LoggerFactory
import kotlin.reflect.KClass

private val logger = LoggerFactory.getLogger("DependencyGraph")

/**
 * Complete dependency graph for all discovered components.
 *
 * The graph contains:
 * - Nodes: Each discovered component type
 * - Edges: Dependency relationships (A depends on B)
 * - Secondary type bindings: Multi-type binding registry
 *
 * @param nodes Map of component type to node information
 * @param edges Map of component type to set of types it depends on
 * @param secondaryTypeBindings Map of interface type to set of components providing it
 * @param koinProvidedTypes Set of types already available in Koin (from features)
 */
data class DependencyGraph(
    val nodes: Map<KClass<*>, ComponentNode> = emptyMap(),
    val edges: Map<KClass<*>, Set<KClass<*>>> = emptyMap(),
    val secondaryTypeBindings: Map<KClass<*>, Set<KClass<*>>> = emptyMap(),
    val koinProvidedTypes: Set<KClass<*>> = emptySet()
) {

    /**
     * Get all direct dependencies of a component.
     *
     * @param type The component type
     * @return Set of types this component directly depends on
     */
    fun getDependencies(type: KClass<*>): Set<KClass<*>> =
        edges[type] ?: emptySet()

    /**
     * Get dependency nodes that participate in component lifecycle ordering.
     *
     * Constructor dependencies may target secondary types such as interfaces.
     * Those interfaces are not graph nodes themselves, so lifecycle algorithms
     * must normalize them to the discovered concrete provider nodes.
     */
    fun getDependencyNodes(type: KClass<*>): Set<KClass<*>> =
        getDependencies(type).flatMap { dependency ->
            when {
                dependency in nodes -> listOf(dependency)
                else -> getProvidersOfSecondaryType(dependency).toList()
            }
        }.toSet()

    /**
     * Get all transitive dependencies of a component (including indirect).
     *
     * @param type The component type
     * @return Set of all types this component transitively depends on
     */
    fun getTransitiveDependencies(type: KClass<*>): Set<KClass<*>> {
        val visited = mutableSetOf<KClass<*>>()
        val queue = mutableListOf(type)

        while (queue.isNotEmpty()) {
            val current = queue.removeAt(0)
            if (current in visited) continue

            visited.add(current)
            queue.addAll(getDependencyNodes(current))
        }

        visited.remove(type)
        return visited
    }

    /**
     * Check if a type is available (either in Koin or discoverable).
     *
     * @param type The type to check
     * @return true if available from Koin or as discovered component
     */
    fun isAvailable(type: KClass<*>): Boolean =
        type in koinProvidedTypes || type in nodes

    /**
     * Get providers of a secondary type binding.
     *
     * @param interfaceType The interface type to look up
     * @return Set of component types that provide this interface
     */
    fun getProvidersOfSecondaryType(interfaceType: KClass<*>): Set<KClass<*>> =
        secondaryTypeBindings[interfaceType] ?: emptySet()

    /**
     * Check if a dependency can be resolved.
     *
     * @param type The required type
     * @return true if the type is available directly or via secondary type binding
     */
    fun canResolve(type: KClass<*>): Boolean =
        isAvailable(type) || getProvidersOfSecondaryType(type).isNotEmpty()

    /**
     * Get number of nodes in the graph.
     */
    fun nodeCount(): Int = nodes.size

    /**
     * Get total number of edges in the graph.
     */
    fun edgeCount(): Int = edges.values.sumOf { it.size }

    /**
     * Get components with no dependencies (leaf nodes).
     *
     * @return Set of component types that have no dependencies
     */
    fun getLeafComponents(): Set<KClass<*>> =
        nodes.keys.filter { getDependencies(it).isEmpty() }.toSet()

    /**
     * Get components that depend on all others (root nodes).
     *
     * @return Set of component types that nothing depends on
     */
    fun getRootComponents(): Set<KClass<*>> {
        val hasDependents = mutableSetOf<KClass<*>>()
        edges.values.forEach { deps -> hasDependents.addAll(deps) }
        return nodes.keys.subtract(hasDependents)
    }

    /**
     * Get a topological ordering of nodes.
     *
     * Useful for determining instantiation order.
     * Components with no dependencies come first.
     *
     * @return List of component types in topological order (if acyclic)
     * @throws IllegalStateException if graph contains cycles
     */
    fun topologicalSort(): List<KClass<*>> {
        // Extension points that declare joinsDependencyGraph = false (migrations) have their
        // own lifecycle and must not take part in component instantiation order.
        val componentsToSort = mutableSetOf<KClass<*>>()
        val migrationsFound = mutableSetOf<KClass<*>>()

        for (componentType in nodes.keys) {
            if (ExtensionPoints.joinsDependencyGraph(componentType)) {
                componentsToSort.add(componentType)
            } else {
                migrationsFound.add(componentType)
            }
        }

        logger.debug("Topological sort: {} components to sort, {} migrations excluded",
            componentsToSort.size, migrationsFound.size)
        if (componentsToSort.isNotEmpty()) {
            logger.debug("  Components: {}",
                componentsToSort.joinToString(", ") { it.simpleName.toString() })
        }
        if (migrationsFound.isNotEmpty()) {
            logger.debug("  Migrations (excluded): {}",
                migrationsFound.joinToString(", ") { it.simpleName.toString() })
        }

        val result = DiscoveryRules.topologicalPrefix(componentsToSort, ::getDependencyNodes)

        if (result.size != componentsToSort.size) {
            logger.error("Expected {} components but got {} in sorted order", componentsToSort.size, result.size)
            logger.error("Components in graph: {}", componentsToSort.map { it.simpleName })
            logger.error("Components in result: {}", result.map { it.simpleName })
            throw IllegalStateException("Graph contains cycles (after excluding ${nodes.size - componentsToSort.size} migration classes)")
        }

        logger.debug("Topological sort result ({} components):", result.size)
        result.forEachIndexed { index, componentType ->
            logger.debug("  [{}] {}", index + 1, componentType.simpleName)
        }

        return result
    }

    /**
     * Get a human-readable description of the graph.
     *
     * @return String representation of the graph
     */
    fun describe(): String = buildString {
        appendLine("Dependency Graph:")
        appendLine("  Nodes: ${nodeCount()}")
        appendLine("  Edges: ${edgeCount()}")
        appendLine("  Koin types: ${koinProvidedTypes.size}")
        appendLine("  Secondary type bindings: ${secondaryTypeBindings.size}")
        appendLine()

        if (nodes.isNotEmpty()) {
            appendLine("Components:")
            nodes.values.forEach { node ->
                appendLine("  ${node.describe().replace("\n", "\n    ")}")
            }
        }
    }
}
