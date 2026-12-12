package io.github.darkryh.katalyst.di.aot

import io.github.darkryh.katalyst.core.annotation.KatalystInternalApi
import io.github.darkryh.katalyst.core.di.KatalystContainer
import io.github.darkryh.katalyst.di.exception.FatalDependencyValidationException
import io.github.darkryh.katalyst.di.extension.ExtensionPoints
import io.github.darkryh.katalyst.discovery.model.PlanData
import io.github.darkryh.katalyst.discovery.model.PlanRoute
import java.nio.file.Files
import java.nio.file.Path
import kotlin.reflect.KClass

/**
 * Renders what a linked plan decided for a set of scan roots in the line format of the discovery goldens
 * (`src/test/resources/golden`), so the goldens that froze the former runtime discovery can be compared with the
 * plan the application boots on. It is also the plan dump tool: see `harness/dump-aot-plan.py`.
 *
 * Only facts a plan carries are rendered: categories, tables, configurations, route install order, each
 * component's constructor descriptor, instantiability, aliases, multibindings and dependencies, the live probes of
 * preflight with their validation outcome, and the registration order. Facts only the previous inspection
 * produced (constructor visibility, requested/deferred/mode of a dependency, graph edges) are absent here and are
 * projected away from the golden by the comparison.
 */
@KatalystInternalApi
object PlannedDiscoverySnapshot {
    /**
     * Renders the plan found on the class path, so an installed application's plan can be inspected or compared with a
     * golden: `<output | -> [scan package]...`. `-` writes to standard output. Without packages the plan's own roots
     * are used (a production plan); packages must equal those roots for a production plan and lie inside the coverage
     * of a test plan.
     */
    @JvmStatic
    fun main(args: Array<String>) {
        require(args.isNotEmpty()) { "Usage: PlannedDiscoverySnapshot <output | -> [scan package]..." }
        val roots = args.drop(1)
        val text = if (roots.isEmpty()) {
            val plan = LoadedPlan.load()
            render(plan, plan.data.roots, null)
        } else {
            capture(*roots.toTypedArray())
        }
        if (args.first() == "-") print(text) else Files.writeString(Path.of(args.first()), text)
    }

    /**
     * The plan on the class path for [roots], as a boot of those roots would select it (a test plan is re-linked for
     * them). When [container] is absent, preflight sees no external bindings beyond the platform contracts.
     */
    fun capture(vararg roots: String, container: KatalystContainer? = null): String =
        render(LoadedPlan.load(roots.toList()), roots.toList(), container)

    /** A plan produced in-process for [roots], resolved through [loader]. */
    fun capture(data: PlanData, loader: ClassLoader, container: KatalystContainer? = null): String =
        render(object : LoadedPlan(data, loader) {
            // The generated classes of this plan are not on the launch class path.
            override fun type(name: String): KClass<*> = Class.forName(name, false, loader).kotlin
        }, data.roots, container)

    private fun render(plan: LoadedPlan, roots: List<String>, container: KatalystContainer?): String {
        val data = plan.data
        val probes = ProbeContainer(container)
        val failure = try {
            plan.validateLinkedDependencies(probes, emptySet())
            null
        } catch (failure: FatalDependencyValidationException) {
            failure
        }
        return buildString {
            appendLine("# discovery snapshot v1")
            appendLine("roots ${roots.joinToString()}")
            appendLine("probe container ${if (container == null) "empty" else "provided"}")
            for (point in ExtensionPoints.all) {
                appendLine("category ${point.id}")
                data.categories[point.id].orEmpty().forEach { appendLine("  $it") }
            }
            appendLine("tables")
            for (table in data.tables) {
                val kind = if (table in data.schemaOnlyTables) " (schema-only)" else ""
                appendLine("  $table$kind")
            }
            appendLine("configs")
            data.configs.forEach { appendLine("  $it") }
            appendLine("routes")
            for (route in routesInSnapshotOrder(data.routes)) {
                appendLine("  ${route.order} ${route.owner}.${route.name}${route.descriptor}")
            }
            appendLine("binding nodes")
            for (component in data.components) {
                appendLine("  ${component.name} constructor=${component.constructorDescriptor}" +
                    " instantiable=${component.instantiable}")
                appendLine("    aliases=${component.aliases.joinToString()}")
                appendLine("    analyzer aliases=${component.analyzerAliases.joinToString()}")
                appendLine("    multibindings=${component.multiBindings.joinToString()}")
                for (dependency in component.dependencies) {
                    appendLine("    dependency ${dependency.name ?: "param"} type=${dependency.type}" +
                        " qualifier=${dependency.qualifier} optional=${dependency.optional}" +
                        " nullable=${if (dependency.property) null else dependency.nullable}" +
                        " source=${if (dependency.property) "WELL_KNOWN_PROPERTY" else "CONSTRUCTOR"}")
                }
            }
            appendLine("analyzer probes")
            probes.calls.forEach { appendLine("  $it") }
            appendLine("validation ${if (failure == null) "passed" else "failed"}")
            failure?.validationErrors?.forEach {
                appendLine("  ${it.javaClass.simpleName} ${it.message.replace("\n", "\\n")}")
            }
            appendLine("computed order")
            data.order.forEach { appendLine("  $it") }
        }
    }

    /**
     * Installation sorts by priority. Within a priority each owner keeps its positions but its methods are ordered
     * by name and descriptor, because the JVM's declared-method order varies between runs.
     */
    private fun routesInSnapshotOrder(routes: List<PlanRoute>): List<PlanRoute> {
        val byPriority = routes.sortedBy { it.order }
        val withinOwner = byPriority.groupBy { it.order to it.owner }
            .mapValues { (_, methods) -> methods.sortedBy { it.name + it.descriptor }.iterator() }
        return byPriority.map { withinOwner.getValue(it.order to it.owner).next() }
    }

    private class ProbeContainer(private val delegate: KatalystContainer?) : KatalystContainer {
        val calls = mutableListOf<String>()

        override fun contains(type: KClass<*>, qualifier: String?): Boolean {
            val key = "contains ${type.javaObjectType.name} qualifier=$qualifier"
            return try {
                (delegate?.contains(type, qualifier) ?: false).also { calls += "$key -> $it" }
            } catch (error: Exception) {
                calls += "$key -> ${error.javaClass.name}: ${error.message}"
                throw error
            }
        }

        override fun <T : Any> get(type: KClass<T>, qualifier: String?): T =
            checkNotNull(delegate) { "Discovery inspection cannot resolve $type" }.get(type, qualifier)
        override fun <T : Any> getOrNull(type: KClass<T>, qualifier: String?): T? = delegate?.getOrNull(type, qualifier)
        override fun <T : Any> getAll(type: KClass<T>): List<T> = delegate?.getAll(type).orEmpty()
    }
}
