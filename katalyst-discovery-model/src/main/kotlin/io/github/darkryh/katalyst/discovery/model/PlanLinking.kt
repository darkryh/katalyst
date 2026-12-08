package io.github.darkryh.katalyst.discovery.model

import io.github.darkryh.katalyst.conventions.KatalystConventions as Names

/**
 * The selection and ordering steps of linking, shared by the build-side linker and the boot-time re-link so a plan
 * re-linked for narrower scan packages is the plan the build would have produced for them.
 */
object PlanLinking {
    /** Component names per category in discovery order; [accept] decides which walked classes are components. */
    fun categories(view: PackageViewModel, accept: (category: String, name: String) -> Boolean): Map<String, List<String>> =
        DiscoveryRules.categories.associate { rule ->
            rule.id to view.subtypesOf(rule.marker).filter { accept(rule.id, it) }
        }

    fun configs(view: PackageViewModel, accept: (String) -> Boolean): List<String> =
        (view.annotatedWith(Names.CONFIG_PREFIX) + view.subtypesOf(Names.CONFIG_BINDING)).filter(accept)

    fun tables(view: PackageViewModel, accept: (String) -> Boolean): List<String> =
        view.subtypesOf(Names.EXPOSED_TABLE).filter(accept)

    /** Candidate owners of route functions (file facades) in scanning order. */
    fun routeOwners(view: PackageViewModel, roots: List<String>): List<String> =
        view.typeNames().filter { it.endsWith("Kt") && roots.any(it::startsWith) }

    class Linked(val components: List<PlanComponent>, val order: List<String>)

    /**
     * Resolves which dependencies are open, rejects a provable cycle (when [detectCycles]) and computes the eager
     * registration order for [rows], which are in discovery order.
     */
    fun link(rows: List<PlanComponent>, configs: List<String>, detectCycles: Boolean): Linked {
        val names = rows.mapTo(linkedSetOf()) { it.name }
        val analyzerProviders = linkedMapOf<String, MutableSet<String>>()
        rows.forEach { row -> row.analyzerAliases.forEach { analyzerProviders.getOrPut(it, ::linkedSetOf).add(row.name) } }
        val resolved = names + configs + analyzerProviders.keys
        val nodes = rows.associateBy { it.name }
        val edges = rows.associate { row ->
            row.name to row.dependencies.filterNot { it.optional }.flatMap { dependency ->
                val target = dependency.type
                if (target in names) listOf(target) else analyzerProviders[target].orEmpty()
            }.toSet()
        }
        if (detectCycles) {
            val cycle = findCycle(nodes, edges)
            check(cycle.isEmpty()) { "Katalyst dependency cycle: ${cycle.joinToString(" -> ")}" }
        }
        val eager = rows.filter { it.graph }.mapTo(linkedSetOf()) { it.name }
        val order = DiscoveryRules.topologicalPrefix(eager, edges::getValue)
        check(order.size == eager.size) { "Katalyst dependency ordering failed: ${(eager - order.toSet()).joinToString()}" }
        return Linked(rows.map { row -> row.copy(dependencies = row.dependencies.map { it.copy(open = it.type !in resolved) }) }, order)
    }

    private fun findCycle(nodes: Map<String, PlanComponent>, edges: Map<String, Set<String>>): List<String> {
        val visited = hashSetOf<String>()
        val path = linkedSetOf<String>()
        fun visit(name: String): List<String> {
            if (name in path) return path.dropWhile { it != name } + name
            if (!visited.add(name)) return emptyList()
            path += name
            for (next in edges.getValue(name)) {
                if (nodes.getValue(name).dependencies.firstOrNull { it.type == next }?.optional == true) continue
                val cycle = visit(next)
                if (cycle.isNotEmpty()) return cycle
            }
            path -= name
            return emptyList()
        }
        return nodes.keys.firstNotNullOfOrNull { visit(it).takeIf(List<String>::isNotEmpty) }.orEmpty()
    }
}

/** Re-links a plan for scan packages that are covered by the ones it was built for. */
object PlanRelink {
    /** Whether every root of [actual] equals, or is a sub-package of, a root the plan was linked for. */
    fun covers(detected: List<String>, actual: List<String>): Boolean =
        actual.isNotEmpty() && detected.isNotEmpty() && actual.all { root ->
            detected.any { root == it || root.startsWith("$it.") }
        }

    /**
     * The plan the build would have linked for [roots]. Everything root-independent (per-component constructor and
     * dependency facts, call sites, binders) is taken from [plan]; selection, discovery order, registration order,
     * open requirements and route order are recomputed from [index] by the same code the build runs.
     */
    fun relink(plan: PlanData, index: ViewIndex, roots: List<String>): PlanData {
        require(covers(plan.roots, roots)) { "scan packages $roots are not covered by plan packages ${plan.roots}" }
        val view = PackageViewModel(index, roots)
        val categorySets = plan.categories.mapValues { (_, names) -> names.toHashSet() }
        val categories = PlanLinking.categories(view) { category, name -> name in categorySets.getValue(category) }
        val byName = plan.components.associateBy { it.name }
        val rows = categories.values.flatten().toCollection(linkedSetOf()).map { byName.getValue(it) }
        val configSet = plan.configs.toHashSet()
        val configs = PlanLinking.configs(view) { it in configSet }
        val binderOf = plan.configs.zip(plan.configBinders).toMap()
        val tableSet = plan.tables.toHashSet()
        val tables = PlanLinking.tables(view) { it in tableSet }
        val routesByOwner = plan.routes.groupBy { it.owner }
        val routes = PlanLinking.routeOwners(view, roots).flatMap { routesByOwner[it].orEmpty() }
        val linked = PlanLinking.link(rows, configs, detectCycles = false)
        return plan.copy(
            roots = roots, categories = categories, components = linked.components, order = linked.order,
            tables = tables, configs = configs, routes = routes, configBinders = configs.map { binderOf.getValue(it) },
        )
    }
}
