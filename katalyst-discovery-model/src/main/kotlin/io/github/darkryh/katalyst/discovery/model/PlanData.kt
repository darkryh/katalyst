package io.github.darkryh.katalyst.discovery.model

import java.io.DataInputStream
import java.io.DataOutputStream

/** Names-only, versioned interchange between the build linker and runtime bootstrap. */
data class PlanData(
    val roots: List<String>,
    val javaVersion: Int,
    val classpath: ClasspathSeal,
    val categories: Map<String, List<String>>,
    val components: List<PlanComponent>,
    val order: List<String>,
    val tables: List<String>,
    val configs: List<String>,
    val routes: List<PlanRoute>,
    /** Per entry of [configs]: index into the generated config-binder table, or [PlanFormat.NO_CALL_SITE] (bind via `ConfigBinder`). */
    val configBinders: List<Int> = configs.map { PlanFormat.NO_CALL_SITE },
    /** Optional metadata and build-side contributions, keyed by section id. */
    val sections: Map<String, ByteArray> = emptyMap(),
    /** JVM entry-point class for a production launch. */
    val mainClass: String? = null,
    /** A test plan carries coverage facts and must be linked for the selected test roots. */
    val testPlan: Boolean = false,
    /** Entries in [tables] that carry only the schema marker. */
    val schemaOnlyTables: Set<String> = emptySet(),
    /** Every class the runtime asks for by name. The position is the index of its literal in the generated registry. */
    val types: List<String> = emptyList(),
    /** Per entry of [tables]: index into the generated table instances, or [PlanFormat.NO_CALL_SITE] (read reflectively). */
    val tableSites: List<Int> = tables.map { PlanFormat.NO_CALL_SITE },
)

data class PlanComponent(
    val name: String,
    val aliases: List<String>,
    val analyzerAliases: List<String>,
    val multiBindings: List<String>,
    val graph: Boolean,
    val instantiable: Boolean,
    val dependencies: List<PlanDependency>,
    val constructorDescriptor: String?,
    /** Index into the generated call-site table, or [PlanFormat.NO_CALL_SITE] when construction is reflective. */
    val factory: Int,
    val fallback: String?,
    /** Whether the class (or an ancestor) may declare a well-known injectable property; superset of the runtime scan. */
    val injectProperties: Boolean,
)

data class PlanDependency(
    val type: String,
    val name: String?,
    val qualifier: String?,
    val optional: Boolean,
    val nullable: Boolean,
    val open: Boolean,
    val property: Boolean = false,
)

data class PlanRoute(
    val owner: String,
    val name: String,
    val descriptor: String,
    val order: Int,
    val applicationReceiver: Boolean,
    /** Index into the generated call-site table, or [PlanFormat.NO_CALL_SITE] for a reflective route. */
    val installer: Int,
)

/** Compact startup descriptor. The human/IDE-readable graph is generated separately. */
object PlanFormat {
    const val VERSION = 9
    private const val VERSION_WITHOUT_REGISTRY = 8
    private const val VERSION_WITHOUT_SCHEMA_ONLY_TABLES = 7
    private const val VERSION_WITHOUT_DEPENDENCY_LABELS = 6
    /** Version of the generated dispatch, helper and contributor contract consumed by this runtime. */
    const val GENERATED_ABI = 2
    private const val MAX_BYTES = 8 * 1024 * 1024
    private const val MAX_RECORDS = 250_000
    private const val MAX_SECTION_BYTES = 2 * 1024 * 1024
    private const val MAX_ALL_SECTION_BYTES = 4 * 1024 * 1024
    const val NO_CALL_SITE = -1
    const val RESOURCE = "META-INF/katalyst/boot-plan.bin"
    /** Optional UTF-8 Gradle project path for a test plan. */
    const val TEST_PROJECT_SECTION = "katalyst.gradle.test-project"
    const val GENERATED_PACKAGE = "io.github.darkryh.katalyst.aot.generated"
    /** The generated registry: class literals and direct constructor, route, table and property access. */
    const val CALL_SITES = "$GENERATED_PACKAGE.KatalystCallSites"
    /** The generated class binding configuration types directly (only written when at least one type qualifies). */
    const val CONFIG_BINDERS = "$GENERATED_PACKAGE.KatalystConfigBinders"
    /** Simple-name prefix of generated access helpers, which live in the package of the members they reach. */
    const val ACCESS_HELPER_PREFIX = "KatalystAotAccess\$"

    fun write(output: DataOutputStream, plan: PlanData): Unit = with(output) {
        writeInt(VERSION)
        writeInt(GENERATED_ABI)
        writeNullable(plan.mainClass)
        writeBoolean(plan.testPlan)
        writeStrings(plan.roots)
        writeInt(plan.javaVersion)
        writeUTF(plan.classpath.application)
        writeStrings(plan.classpath.dependencies)
        writeUTF(plan.classpath.archive)
        writeUTF(plan.classpath.archiveNote)
        writeStrings(plan.classpath.applicationEntries)
        writeUTF(plan.classpath.applicationPayload)
        writeList(plan.classpath.manifestEdges.entries.toList()) { (signature, edges) ->
            writeUTF(signature)
            writeStrings(edges)
        }
        writeList(plan.categories.entries.toList()) { (key, value) ->
            writeUTF(key)
            writeStrings(value)
        }
        writeList(plan.components) { component ->
            writeUTF(component.name)
            writeStrings(component.aliases)
            writeStrings(component.analyzerAliases)
            writeStrings(component.multiBindings)
            writeBoolean(component.graph)
            writeBoolean(component.instantiable)
            writeList(component.dependencies) { dependency ->
                writeUTF(dependency.type)
                writeNullable(dependency.name)
                writeNullable(dependency.qualifier)
                writeBoolean(dependency.optional)
                writeBoolean(dependency.nullable)
                writeBoolean(dependency.open)
                writeBoolean(dependency.property)
            }
            writeNullable(component.constructorDescriptor)
            writeInt(component.factory)
            writeNullable(component.fallback)
            writeBoolean(component.injectProperties)
        }
        writeStrings(plan.order)
        writeStrings(plan.tables)
        writeStrings(plan.configs)
        writeList(plan.routes) { route ->
            writeUTF(route.owner)
            writeUTF(route.name)
            writeUTF(route.descriptor)
            writeInt(route.order)
            writeBoolean(route.applicationReceiver)
            writeInt(route.installer)
        }
        writeList(plan.configBinders) { writeInt(it) }
        writeList(plan.sections.entries.toList()) { (key, value) ->
            writeUTF(key)
            writeInt(value.size)
            write(value)
        }
        writeStrings(plan.classpath.dependencyLabels)
        writeStrings(plan.schemaOnlyTables.sorted())
        writeStrings(plan.types)
        writeList(plan.tableSites) { writeInt(it) }
    }

    /** Decodes and validates a complete plan within fixed aggregate byte and record budgets. */
    fun read(input: DataInputStream): PlanData {
        val bounded = BoundedData(input, "boot plan", MAX_BYTES, MAX_RECORDS)
        with(bounded.input) {
            val version = readInt()
            require(version in VERSION_WITHOUT_DEPENDENCY_LABELS..VERSION) {
                "plan format version $version, expected $VERSION_WITHOUT_DEPENDENCY_LABELS through $VERSION"
            }
            checkGeneratedAbi(readInt())
            val mainClass = readNullable()
            val testPlan = readBoolean()
            fun strings() = bounded.list(::readUTF)
            var sectionBudget = MAX_ALL_SECTION_BYTES
            val roots = strings()
            val javaVersion = readInt()
            val classpath = ClasspathSeal(
                readUTF(), strings(), readUTF(), readUTF(), strings(), readUTF(), bounded.named(::strings),
            )
            val plan = PlanData(
                roots = roots,
                javaVersion = javaVersion,
                classpath = classpath,
                categories = bounded.named(::strings),
                components = bounded.list {
                    PlanComponent(
                        readUTF(), strings(), strings(), strings(), readBoolean(), readBoolean(),
                        bounded.list {
                            PlanDependency(readUTF(), readNullable(), readNullable(), readBoolean(), readBoolean(),
                                readBoolean(), readBoolean())
                        },
                        readNullable(), readInt(), readNullable(), readBoolean(),
                    )
                },
                order = strings(),
                tables = strings(),
                configs = strings(),
                routes = bounded.list { PlanRoute(readUTF(), readUTF(), readUTF(), readInt(), readBoolean(), readInt()) },
                configBinders = bounded.list(::readInt),
                sections = bounded.named {
                    val size = readInt()
                    require(size in 0..minOf(MAX_SECTION_BYTES, sectionBudget)) { "Invalid plan section size: $size" }
                    sectionBudget -= size
                    bounded.bytes(size)
                },
                mainClass = mainClass,
                testPlan = testPlan,
            )
            val labeledPlan = if (version == VERSION_WITHOUT_DEPENDENCY_LABELS) plan else
                plan.copy(classpath = classpath.copy(dependencyLabels = strings()))
            val schemaPlan = if (version <= VERSION_WITHOUT_SCHEMA_ONLY_TABLES) labeledPlan else
                labeledPlan.copy(schemaOnlyTables = strings().requireUnique("schema-only table"))
            val completePlan = if (version <= VERSION_WITHOUT_REGISTRY) schemaPlan else
                schemaPlan.copy(types = strings(), tableSites = bounded.list(::readInt))
            bounded.complete()
            validate(completePlan)
            return completePlan
        }
    }

    internal fun checkGeneratedAbi(version: Int) {
        require(version == GENERATED_ABI) { "generated AOT ABI version $version, expected $GENERATED_ABI. Rebuild the plan." }
    }

    private fun validate(plan: PlanData) {
        require(plan.roots == DiscoveryRules.roots(plan.roots)) { "Invalid or unordered plan roots" }
        require(plan.testPlan || (plan.roots.isNotEmpty() && !plan.mainClass.isNullOrBlank())) { "Missing production launch identity" }
        require(plan.javaVersion >= 21) { "Invalid plan JVM feature ${plan.javaVersion}" }
        val app = plan.classpath.applicationEntries.toSet()
        val dependencies = plan.classpath.dependencies.toSet()
        val labels = plan.classpath.dependencyLabels
        require(labels.isEmpty() || labels.size == plan.classpath.dependencies.size) { "Invalid plan dependency label count" }
        require(plan.classpath.manifestEdges.all { (signature, edges) ->
            signature.startsWith("jar:") && (signature in app || signature in dependencies) &&
                edges.isNotEmpty() && edges.none(String::isBlank)
        }) { "Invalid plan manifest edge references" }
        val components = plan.components.map { it.name }.requireUnique("plan component")
        val categoryNames = DiscoveryRules.categories.map { it.id }.toSet()
        require(plan.categories.keys == categoryNames) { "Invalid plan categories" }
        val members = plan.categories.values.flatMap { it.requireUnique("plan category member") }.toSet()
        require(members == components) { "Plan categories reference different components" }
        val order = plan.order.requireUnique("plan registration order entry")
        require(if (plan.testPlan) order.isEmpty() else order == plan.components.filter { it.graph }.map { it.name }.toSet()) {
            "Plan registration order references different eager components"
        }
        val tables = plan.tables.requireUnique("plan table")
        require(tables.containsAll(plan.schemaOnlyTables)) { "Schema-only tables must be present in the plan tables" }
        plan.configs.requireUnique("plan configuration")
        require(plan.configs.size == plan.configBinders.size) { "Plan configuration and binder counts differ" }
        plan.routes.map { Triple(it.owner, it.name, it.descriptor) }.requireUnique("plan route")
        require(plan.components.all { (it.factory == NO_CALL_SITE || (it.instantiable && it.fallback == null)) &&
            (!it.instantiable || it.constructorDescriptor != null || it.factory == NO_CALL_SITE) }) {
            "Invalid plan constructor call site"
        }
        checkSites(plan.components.map { it.factory }, "constructor")
        checkSites(plan.routes.map { it.installer }, "route")
        checkSites(plan.configBinders, "config binder")
        plan.types.requireUnique("plan type")
        require(plan.tables.size == plan.tableSites.size) { "Plan table and instance counts differ" }
        checkSites(plan.tableSites, "table")
    }

    private fun checkSites(sites: List<Int>, label: String) {
        val direct = sites.filter { it != NO_CALL_SITE }
        val unique = direct.requireUnique("$label call site")
        require(unique.all { it in 0 until direct.size }) { "Invalid $label call-site index" }
    }

    private inline fun <T> DataOutputStream.writeList(values: List<T>, write: (T) -> Unit) {
        writeInt(values.size)
        values.forEach(write)
    }

    private fun DataOutputStream.writeStrings(values: List<String>) = writeList(values, ::writeUTF)
    private fun DataOutputStream.writeNullable(value: String?) {
        writeBoolean(value != null)
        if (value != null) writeUTF(value)
    }
    private fun DataInputStream.readNullable(): String? = if (readBoolean()) readUTF() else null
}
