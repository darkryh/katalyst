package io.github.darkryh.katalyst.di.aot

import io.github.darkryh.katalyst.core.di.KatalystContainer
import io.github.darkryh.katalyst.di.analysis.ComponentNode
import io.github.darkryh.katalyst.di.analysis.Dependency
import io.github.darkryh.katalyst.di.analysis.DependencyGraph
import io.github.darkryh.katalyst.di.analysis.DependencySource
import io.github.darkryh.katalyst.di.analysis.KnownPlatformTypes
import io.github.darkryh.katalyst.di.exception.FatalDependencyValidationException
import io.github.darkryh.katalyst.di.validation.DependencyValidator
import io.github.darkryh.katalyst.transactions.manager.DatabaseTransactionManager
import org.slf4j.LoggerFactory
import java.util.BitSet
import kotlin.reflect.KClass

private val logger = LoggerFactory.getLogger("KatalystAot")

/** Runs live probes in analyzer order and materializes the diagnostic graph only on failure. */
internal fun LoadedPlan.validateLinkedDependencies(
    container: KatalystContainer,
    additionalTypes: Set<KClass<*>>,
) {
    val prebound = KnownPlatformTypes.alwaysAvailableContracts +
        KnownPlatformTypes.loadOptionalFeatureContracts(logger) + additionalTypes + data.configs.map(::type)
    val preboundNames = prebound.mapTo(hashSetOf()) { it.java.name }
    val types = HashMap<String, KClass<*>>()
    fun loaded(name: String): KClass<*> = types.getOrPut(name) { type(name) }

    val transactionManager = DatabaseTransactionManager::class.java.name
    val resolved = BitSet()
    var occurrence = 0
    var invalid = false
    for (component in data.components) {
        invalid = invalid || !component.instantiable
        for (dependency in component.dependencies) {
            val bound = dependency.type in preboundNames
            val available = bound || container.probe(loaded(dependency.type)) || !dependency.open
            resolved.set(occurrence++, available)
            // Well-known property validation uses graph providers even when a live probe succeeded.
            invalid = invalid || (!dependency.optional && !available) ||
                (dependency.type == transactionManager && dependency.open && !bound)
        }
    }
    if (!invalid) return

    occurrence = 0
    val secondary = linkedMapOf<KClass<*>, MutableSet<KClass<*>>>()
    val nodes = data.components.associate { component ->
        val type = loaded(component.name)
        val aliases = component.analyzerAliases.map(::loaded)
        aliases.forEach { secondary.getOrPut(it, ::linkedSetOf).add(type) }
        val dependencies = component.dependencies.map { dependency ->
            Dependency(
                type = loaded(dependency.type),
                parameterName = dependency.name ?: "param",
                isOptional = dependency.optional,
                isResolvable = resolved[occurrence++],
                source = if (dependency.property) DependencySource.WELL_KNOWN_PROPERTY else DependencySource.CONSTRUCTOR,
                qualifierName = dependency.qualifier,
            )
        }
        type to ComponentNode(type, dependencies, aliases, true, component.instantiable)
    }
    val edges = nodes.mapValues { (_, node) ->
        node.dependencies.filterNot { it.isOptional || it.isDeferred }.mapTo(linkedSetOf()) { it.type }
    }
    val graph = DependencyGraph(nodes, edges, secondary, prebound)
    val validator = DependencyValidator(graph)
    // The linker already validates cycles. Keep the remaining passes in legacy diagnostic order.
    val errors = validator.findMissingDependencies() + validator.findUninstantiableTypes() +
        validator.validateWellKnownProperties() + validator.validateSecondaryTypeBindings()
    if (errors.isNotEmpty()) {
        throw FatalDependencyValidationException(errors, data.categories.mapValues { (_, names) ->
            names.mapTo(linkedSetOf(), ::loaded)
        })
    }
}

private fun KatalystContainer.probe(type: KClass<*>): Boolean =
    try {
        contains(type)
    } catch (failure: Exception) {
        logger.debug("Type {} not directly available in container: {}", type.simpleName, failure.message)
        false
    }
