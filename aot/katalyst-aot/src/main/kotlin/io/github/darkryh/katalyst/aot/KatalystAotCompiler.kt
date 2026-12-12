package io.github.darkryh.katalyst.aot

import io.github.darkryh.katalyst.aot.spi.KotlinFacts
import io.github.darkryh.katalyst.conventions.KatalystConventions as Names
import io.github.darkryh.katalyst.discovery.model.ClasspathSeal
import io.github.darkryh.katalyst.discovery.model.DiscoveryRules
import io.github.darkryh.katalyst.discovery.model.GenerationManifest
import io.github.darkryh.katalyst.discovery.model.PlanComponent
import io.github.darkryh.katalyst.discovery.model.PlanData
import io.github.darkryh.katalyst.discovery.model.PlanLinking
import io.github.darkryh.katalyst.discovery.model.ViewIndex
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import io.github.darkryh.katalyst.discovery.model.PlanRoute
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.MethodInsnNode
import java.io.DataOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.metadata.ClassKind
import kotlin.metadata.kind
import kotlin.metadata.jvm.KotlinClassMetadata

/** Distinguishes an exact production plan from coverage for a test suite. */
enum class RootsMode { SINGLE_VIEW, UNION }

/** Post-compile discovery and linking. Reads application bytecode without loading application classes. */
object KatalystAotCompiler {
    /** Links one production view for [mainClass] or emits coverage for tests. */
    fun generate(
        application: List<File>, dependencies: List<File>, javaVersion: Int, output: File, graph: File,
        contributorClasspath: List<File> = emptyList(),
        rootsMode: RootsMode = RootsMode.SINGLE_VIEW, rootsOverride: List<String>? = null, mainClass: String? = null,
        platformHome: File? = null,
    ): String = generate(
        application, dependencies, javaVersion, output, graph, contributorClasspath,
        rootsMode, rootsOverride, mainClass, platformHome, testProjectPath = null,
    )

    /** Links a plan and records [testProjectPath] for coverage diagnostics in UNION mode when supplied. */
    fun generate(
        application: List<File>, dependencies: List<File>, javaVersion: Int, output: File, graph: File,
        contributorClasspath: List<File>, rootsMode: RootsMode, rootsOverride: List<String>?, mainClass: String?,
        platformHome: File?, testProjectPath: String?,
    ): String {
        output.absoluteFile.parentFile.mkdirs()
        val staged = Files.createTempDirectory(output.absoluteFile.parentFile.toPath(), ".katalyst-link-").toFile()
        try {
            val result = link(application, dependencies, javaVersion, staged, graph, contributorClasspath, rootsMode,
                rootsOverride, mainClass, platformHome, testProjectPath)
            check(output.deleteRecursively()) { "Cannot replace generated AOT output $output" }
            Files.move(staged.toPath(), output.toPath(), StandardCopyOption.ATOMIC_MOVE)
            return result
        } finally {
            staged.deleteRecursively()
        }
    }

    private fun link(
        application: List<File>, dependencies: List<File>, javaVersion: Int, output: File, graph: File,
        contributorClasspath: List<File>, rootsMode: RootsMode, rootsOverride: List<String>?, mainClass: String?,
        platformHome: File?, testProjectPath: String?,
    ): String {
        graph.delete()
        val app = application.filter(File::exists)
        val runtime = dependencies.filter(File::exists)
        val linkedClasspath = ClasspathSeal.link(app, runtime, javaVersion)
        val testPlan = rootsMode == RootsMode.UNION
        ClassFiles(linkedClasspath.app, linkedClasspath.dependencies, javaVersion, platformHome).use { files ->
            files.checkReservedPaths()
            val roots = if (testPlan) {
                rootsOverride?.let(DiscoveryRules::roots) ?: PackageRoots.testCoverage(files)
                    ?: return "test plan coverage could not be inferred, so no test plan was generated; set `testScanPackages` in the `katalyst { }` Gradle extension"
            } else {
                val entryPoint = requireNotNull(mainClass) { "Set application.mainClass to the JVM entry point for the Katalyst plan." }
                productionRoots(files, entryPoint, rootsOverride)
            }
            if (files.facts("$DI_AOT/AotCallSites".binaryName()) == null) {
                check(testPlan) { "The resolved application runtime does not provide the AOT SPI for $mainClass.main." }
                return "the resolved test runtime does not provide the AOT SPI"
            }
            val view = PackageView(files, roots)
            val callables = Callables(files)
            val emitter = CallSiteEmitter(output) { files.facts(it)?.isPublic() != false }
            val categories = PlanLinking.categories(view.model()) { _, name -> view.isComponent(name) }
            val names = categories.values.flatten().toCollection(linkedSetOf())
            val configs = if (files.facts(Names.CONFIG_BINDING) == null) emptyList() else
                PlanLinking.configs(view.model(), view::isConcrete)
            val markedTables = view.model().subtypesOf(Names.SCHEMA_TABLE).filterTo(hashSetOf()) { name ->
                val node = checkNotNull(files.facts(name))
                if (node.access and Opcodes.ACC_INTERFACE != 0) return@filterTo false
                val kind = (KotlinFacts.readMetadata(node) as? KotlinClassMetadata.Class)?.kmClass?.kind
                require(Names.EXPOSED_TABLE in files.ancestors(name) &&
                    (kind == ClassKind.OBJECT || kind == ClassKind.COMPANION_OBJECT)
                ) { "Cannot link schema table $name: SchemaTable must be a Kotlin object that extends Exposed Table" }
                true
            }
            val tables = PlanLinking.tables(view.model()) {
                it in markedTables || (view.isConcrete(it) && Names.TABLE in files.ancestors(it))
            }
            val schemaOnlyTables = tables.filterTo(linkedSetOf()) { it in markedTables && Names.TABLE !in files.ancestors(it) }
            val binders = ConfigBinders(files)
            val binderEmitter = ConfigBinderEmitter(output)
            val configBinders = configs.map { name ->
                binderEmitter.add(binders.requirePlan(checkNotNull(files.facts(name))))
            }
            binderEmitter.finish()
            val components = names.map { name ->
                val node = checkNotNull(files.facts(name))
                val interfaces = node.interfaces.map(String::binaryName)
                val ancestors = files.ancestors(name)
                val constructor = if (Names.READINESS_CHECK in ancestors) {
                    try {
                        checkNotNull(callables.constructorForPlan(node)) { "No usable constructor" }
                    } catch (failure: IllegalStateException) {
                        throw IllegalStateException(
                            "Cannot link readiness check $name: ReadinessCheck must be an instantiable " +
                                "component. Use a top-level class or a Kotlin object. ${failure.message}",
                            failure,
                        )
                    }
                } else {
                    callables.constructorForPlan(node)
                }
                val implemented = DiscoveryRules.categories.filter { it.marker in ancestors }
                PlanComponent(
                    name, interfaces.filter(DiscoveryRules::isRegistrationAlias),
                    interfaces.filter(DiscoveryRules::isAnalyzerAlias), implemented.filter { it.multi }.map { it.marker },
                    implemented.none { it.deferred }, constructor != null,
                    constructor?.dependencies.orEmpty() + callables.wellKnownProperties(node),
                    constructor?.descriptor,
                    constructor?.takeIf { it.fallback == null }?.let {
                        emitter.constructor(node.name, it.descriptor, it.defaultsDescriptor, it.dependencies, it.helper,
                            it.accessorDescriptor)
                    } ?: PlanFormat.NO_CALL_SITE,
                    constructor?.fallback,
                    callables.mayInjectProperties(node),
                )
            }
            val linked = if (testPlan) null else PlanLinking.link(components, configs)
            val routes = routes(view, files, roots, callables, emitter)
            val tableSites = tables.map { callables.table(it, it in markedTables, emitter) }
            val members = callables.linkedMembers(emitter)
            val types = buildSet {
                for (component in components) {
                    add(component.name)
                    addAll(component.aliases)
                    addAll(component.analyzerAliases)
                    component.dependencies.mapTo(this) { it.type }
                }
                addAll(configs)
                addAll(tables)
                addAll(callables.exactTypes())
            }.toList()
            types.forEach(emitter::type)
            emitter.finish()
            val (contributedSections, contributed) = contribute(files, roots, categories, contributorClasspath, output)
            val sections = members + contributedSections
            val projectSection = if (testPlan && !testProjectPath.isNullOrEmpty()) {
                mapOf(PlanFormat.TEST_PROJECT_SECTION to testProjectPath.encodeToByteArray())
            } else emptyMap()
            val plan = PlanData(
                roots, javaVersion, seal(linkedClasspath, javaVersion), categories, linked?.components ?: components,
                linked?.order.orEmpty(), tables, configs, routes, configBinders, sections + projectSection, mainClass, testPlan,
                schemaOnlyTables = schemaOnlyTables, types = types, tableSites = tableSites,
            )
            output.resolve(PlanFormat.RESOURCE).apply {
                parentFile.mkdirs()
                DataOutputStream(outputStream().buffered()).use { PlanFormat.write(it, plan) }
            }
            if (testPlan) output.resolve(ViewIndex.RESOURCE).apply {
                parentFile.mkdirs()
                DataOutputStream(outputStream().buffered()).use { ViewIndex.write(it, view.index) }
            }
            GenerationManifest.write(output)
            GraphExport.write(graph, plan, files::artifact)
            return "${components.size} components, ${routes.size} routes, ${tables.size} tables (${schemaOnlyTables.size} schema-only), ${configs.size} configs " +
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
                    val classes = contribution.classes.toSortedMap()
                    check(contributor.id !in sections) { "Duplicate contributor section ${contributor.id}" }
                    check(contributor.id != PlanFormat.TEST_PROJECT_SECTION) { "Reserved contributor section ${contributor.id}" }
                    for ((name, bytes) in classes) {
                        val path = "$name.class"
                        check(name.split('/').all { part ->
                            part.isNotEmpty() && Character.isJavaIdentifierStart(part.first()) &&
                                part.all(Character::isJavaIdentifierPart)
                        } && output.resolve(path).let { !it.exists() } && !files.containsResource(path)) {
                            "Generated contributor class $name conflicts with another class"
                        }
                        check(org.objectweb.asm.ClassReader(bytes).className == name) {
                            "Generated contributor class $name declares a different binary name"
                        }
                    }
                    for ((name, bytes) in classes) {
                        output.resolve("$name.class").apply {
                            parentFile.mkdirs()
                            writeBytes(bytes)
                        }
                    }
                    sections[contributor.id] = contribution.section
                    notes += "${contributor.id}: ${contribution.section.size} bytes, ${contribution.classes.size} class(es)"
                } catch (failure: Exception) {
                    notes += "${contributor.id} FAILED (${failure.javaClass.simpleName}: ${failure.message}); the runtime will use its dynamic path"
                }
            }
        }
        return sections to notes
    }

    private fun productionRoots(files: ClassFiles, mainClass: String, rootsOverride: List<String>?): List<String> {
        val launch = "$mainClass.main"
        val (inferred, declared) = try {
            PackageRoots.detect(files, mainClass) to rootsOverride?.let(DiscoveryRules::roots)
        } catch (failure: IllegalArgumentException) {
            throw IllegalArgumentException("$launch: ${failure.message}", failure)
        }
        require(inferred?.isNotEmpty() != false && declared?.isNotEmpty() != false) {
            "${DiscoveryRules.EMPTY_ROOTS} Launch: $launch."
        }
        require(inferred == null || declared == null || inferred == declared) {
            "$launch proves scanPackages $inferred but Gradle declares $declared. " +
                "Set ${DiscoveryRules.ROOTS_DECLARATION} to match the final DSL call."
        }
        return requireNotNull(declared ?: inferred) {
            "Cannot determine the final scanPackages for $launch. " +
                "Declare the launch roots in Gradle using ${DiscoveryRules.ROOTS_DECLARATION}."
        }
    }

    private fun seal(classpath: ClasspathSeal.Linked, javaVersion: Int): ClasspathSeal {
        val (archive, note) = ClasspathSeal.linkedArchive(classpath.app + classpath.dependencies, javaVersion)
        val (application, appNote) = ClasspathSeal.linkedArchive(classpath.app, javaVersion)
        check(application.isNotEmpty()) { appNote }
        return classpath.seal.copy(archive = archive, archiveNote = note, applicationPayload = application)
    }

    private fun routes(
        view: PackageView, files: ClassFiles, roots: List<String>, callables: Callables, emitter: CallSiteEmitter,
    ): List<PlanRoute> = buildList {
        for (name in PlanLinking.routeOwners(view.model(), roots)) {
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
                }.mapTo(linkedSetOf()) { it.name.removeSuffix("\$default") }
                if (calls.isEmpty()) continue
                add(PlanRoute(name, method.name, method.desc, Names.installOrderFor(calls, method.name),
                    Names.KTOR_APPLICATION in lineage, callables.route(node, method, emitter)))
            }
        }
    }
}
