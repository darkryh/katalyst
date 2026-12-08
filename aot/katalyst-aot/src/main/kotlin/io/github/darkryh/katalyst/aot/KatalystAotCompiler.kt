package io.github.darkryh.katalyst.aot

import io.github.darkryh.katalyst.conventions.KatalystConventions as Names
import io.github.darkryh.katalyst.discovery.model.ClasspathSeal
import io.github.darkryh.katalyst.discovery.model.DiscoveryRules
import io.github.darkryh.katalyst.discovery.model.PlanComponent
import io.github.darkryh.katalyst.discovery.model.PlanData
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import io.github.darkryh.katalyst.discovery.model.PlanRoute
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.MethodInsnNode
import java.io.DataOutputStream
import java.io.File

/** Post-compile discovery and linking. Application classes are read as bytes and never loaded. */
object KatalystAotCompiler {
    fun generate(
        application: List<File>, dependencies: List<File>, javaVersion: Int, output: File, graph: File,
        contributorClasspath: List<File> = emptyList(),
    ): String {
        output.deleteRecursively()
        output.mkdirs()
        graph.delete()
        val app = application.filter(File::exists).distinct()
        val runtime = dependencies.filter(File::exists).distinct()
        val roots = PackageRoots.detect(app)
            ?: return "no single literal scanPackages view; the runtime scanner will be used"
        ClassFiles(app, runtime, javaVersion).use { files ->
            if (files.facts("$DI_AOT/AotCallSites".binaryName()) == null) {
                return "the resolved application runtime does not provide the AOT SPI"
            }
            val view = PackageView(files, roots)
            val callables = Callables(files)
            val emitter = CallSiteEmitter(output)
            val categories = DiscoveryRules.categories.associate { rule ->
                rule.id to view.subtypesOf(rule.marker).filter { view.isComponent(it) }
            }
            val names = categories.values.flatten().toSet()
            val configs = if (files.facts(Names.CONFIG_BINDING) == null) emptyList() else
                (view.annotatedWith(Names.CONFIG_PREFIX) + view.subtypesOf(Names.CONFIG_BINDING)).filter(view::isConcrete)
            val tables = view.subtypesOf(Names.EXPOSED_TABLE).filter {
                view.isConcrete(it) && Names.TABLE in files.ancestors(it)
            }
            val binders = ConfigBinders(files)
            val binderEmitter = ConfigBinderEmitter(output)
            val configBinders = configs.map { name ->
                binders.plan(checkNotNull(files.facts(name))).first?.let(binderEmitter::add) ?: PlanFormat.NO_CALL_SITE
            }
            binderEmitter.finish()
            val components = names.map { name ->
                val node = checkNotNull(files.facts(name))
                val interfaces = node.interfaces.map(String::binaryName)
                val constructor = callables.constructor(node)
                val ancestors = files.ancestors(name)
                val implemented = DiscoveryRules.categories.filter { it.marker in ancestors }
                PlanComponent(
                    name, interfaces.filter(DiscoveryRules::isRegistrationAlias),
                    interfaces.filter(DiscoveryRules::isAnalyzerAlias), implemented.filter { it.multi }.map { it.marker },
                    implemented.none { it.deferred }, constructor != null,
                    constructor?.dependencies.orEmpty() + callables.wellKnownProperties(node),
                    constructor?.descriptor,
                    constructor?.takeIf { it.fallback == null }?.let {
                        emitter.constructor(node.name, it.descriptor, it.defaultsDescriptor, it.dependencies, it.helper)
                    } ?: PlanFormat.NO_CALL_SITE,
                    constructor?.fallback,
                    callables.mayInjectProperties(node),
                )
            }

            val analyzerProviders = linkedMapOf<String, MutableSet<String>>()
            components.forEach { row ->
                row.analyzerAliases.forEach { analyzerProviders.getOrPut(it, ::linkedSetOf).add(row.name) }
            }
            val resolved = names + configs + analyzerProviders.keys
            val nodes = components.associateBy { it.name }
            val edges = components.associate { row ->
                row.name to row.dependencies.filterNot { it.optional }.flatMap { dependency ->
                    val target = dependency.type
                    if (target in names) listOf(target) else analyzerProviders[target].orEmpty()
                }.toSet()
            }
            val cycles = findCycle(nodes, edges)
            check(cycles.isEmpty()) { "Katalyst dependency cycle: ${cycles.joinToString(" -> ")}" }

            val eager = components.filter { it.graph }.mapTo(linkedSetOf()) { it.name }
            val order = DiscoveryRules.topologicalPrefix(eager, edges::getValue)
            check(order.size == eager.size) { "Katalyst dependency ordering failed: ${(eager - order.toSet()).joinToString()}" }
            val routes = routes(view, files, roots, callables, emitter)
            emitter.finish()
            val openComponents = components.map { row ->
                row.copy(dependencies = row.dependencies.map { it.copy(open = it.type !in resolved) })
            }
            val (sections, contributed) = contribute(files, roots, categories, contributorClasspath, output)
            val plan = PlanData(
                roots, javaVersion, seal(app, runtime, roots), categories, openComponents,
                order, tables, configs, routes, configBinders, sections,
            )
            output.resolve(PlanFormat.RESOURCE).apply {
                parentFile.mkdirs()
                DataOutputStream(outputStream().buffered()).use { PlanFormat.write(it, plan) }
            }
            GraphExport.write(graph, plan)
            return "${components.size} components, ${routes.size} routes, ${tables.size} tables, ${configs.size} configs " +
                "(${configBinders.count { it != PlanFormat.NO_CALL_SITE }} generated binders)" +
                if (contributed.isEmpty()) "" else "; contributors: ${contributed.joinToString()}"
        }
    }

    /** Runs the optional-module contributors found in [classpath]; a failing contributor only loses its own section. */
    private fun contribute(
        files: ClassFiles, roots: List<String>, categories: Map<String, List<String>>, classpath: List<File>, output: File,
    ): Pair<Map<String, ByteArray>, List<String>> {
        if (classpath.isEmpty()) return emptyMap<String, ByteArray>() to emptyList()
        val sections = linkedMapOf<String, ByteArray>()
        val notes = mutableListOf<String>()
        ContributorLoader(classpath).use { loader ->
            val context = LinkedContext(files, roots, categories)
            for (contributor in loader.contributors) {
                try {
                    val contribution = contributor.contribute(context)
                    if (contribution == null) {
                        notes += "${contributor.id}: nothing to plan"
                        continue
                    }
                    sections[contributor.id] = contribution.section
                    for ((name, bytes) in contribution.classes.toSortedMap()) {
                        output.resolve("$name.class").apply {
                            parentFile.mkdirs()
                            writeBytes(bytes)
                        }
                    }
                    notes += "${contributor.id}: ${contribution.section.size} bytes, ${contribution.classes.size} class(es)"
                } catch (failure: Exception) {
                    notes += "${contributor.id} FAILED (${failure.javaClass.simpleName}: ${failure.message}); the runtime will use its dynamic path"
                }
            }
        }
        return sections to notes
    }

    private fun seal(app: List<File>, runtime: List<File>, roots: List<String>): ClasspathSeal {
        val (archive, note) = ClasspathSeal.linkedArchive(app + runtime, roots)
        return ClasspathSeal.compute(app, runtime, roots).copy(archive = archive, archiveNote = note)
    }

    private fun routes(
        view: PackageView, files: ClassFiles, roots: List<String>, callables: Callables, emitter: CallSiteEmitter,
    ): List<PlanRoute> = buildList {
        for (name in view.typeNames()) {
            if (!name.endsWith("Kt") || roots.none { name.startsWith(it) }) continue
            val node = files.facts(name) ?: continue
            val seen = hashSetOf<String>()
            for (method in node.methods) {
                val receiver = Type.getArgumentTypes(method.desc).firstOrNull()
                val result = Type.getReturnType(method.desc)
                if (receiver == null || receiver.sort != Type.OBJECT || method.access and Opcodes.ACC_STATIC == 0) continue
                val receiverName = receiver.className
                val lineage = files.ancestors(receiverName) + receiverName
                if (Names.KTOR_ROUTE !in lineage && Names.KTOR_APPLICATION !in lineage) continue
                if (!seen.add(method.name + method.desc.substringBefore(')'))) continue
                if (!DiscoveryRules.routeShape(true, true, result == Type.VOID_TYPE || result.descriptor == "Lkotlin/Unit;")) continue
                val calls = method.instructions.filterIsInstance<MethodInsnNode>().filter {
                    DiscoveryRules.routeDslCall(it.owner, it.name)
                }.mapTo(linkedSetOf()) { it.name }
                if (calls.isEmpty()) continue
                val direct = receiverName in Names.ktorReceiverTypes && callables.isSimpleRoute(node, method)
                add(PlanRoute(name, method.name, method.desc, Names.installOrderFor(calls, method.name),
                    Names.KTOR_APPLICATION in lineage,
                    if (direct) emitter.route(node.name, method.name, method.desc) else PlanFormat.NO_CALL_SITE))
            }
        }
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
