package io.github.darkryh.katalyst.discovery.model

import io.github.darkryh.katalyst.conventions.KatalystConventions as Names

/** Rules over binary names, shared by the classfile linker and the runtime adapters. */
object DiscoveryRules {
    data class Category(
        val id: String,
        val marker: String,
        val optional: Boolean = false,
        val multi: Boolean = false,
        val deferred: Boolean = false,
        val feature: String? = null,
        val enableHint: String? = null,
    )

    val categories = listOf(
        Category("repositories", Names.CRUD_REPOSITORY),
        Category("components", Names.COMPONENT),
        Category("services", Names.SERVICE),
        Category("event handlers", Names.EVENT_HANDLER, multi = true, feature = "events", enableHint = "features { enableEvents() }"),
        Category("ktor modules", Names.KTOR_MODULE, optional = true),
        Category("migrations", Names.KATALYST_MIGRATION, optional = true, multi = true, deferred = true,
            feature = "migrations", enableHint = "features { enableMigrations() }"),
        Category("startup hooks", Names.APPLICATION_INITIALIZER, optional = true, multi = true),
        Category("ready hooks", Names.APPLICATION_READY_INITIALIZER, optional = true, multi = true),
        Category("shutdown hooks", Names.APPLICATION_SHUTDOWN_HOOK, optional = true, multi = true),
        Category("readiness checks", Names.READINESS_CHECK, optional = true, multi = true),
    )

    val baseClassOrder = listOf("services", "components", "repositories", "event handlers", "ktor modules", "migrations",
        "startup hooks", "ready hooks", "shutdown hooks", "readiness checks")

    private val reservedAliases = categories.mapTo(hashSetOf("java.lang.Object", Names.TABLE, Names.SCHEMA_TABLE)) { it.marker }
    private val reservedAnalyzerAliases = setOf("java.lang.Object", Names.COMPONENT, Names.SERVICE,
        Names.CRUD_REPOSITORY, "java.lang.Comparable", "kotlinx.serialization.Serializable")

    fun isRegistrationAlias(name: String): Boolean = name !in reservedAliases && !isKotlinMarker(name)
    fun isAnalyzerAlias(name: String): Boolean = name !in reservedAnalyzerAliases && !isKotlinMarker(name)
    private fun isKotlinMarker(name: String) = name.startsWith("kotlin.jvm.internal.markers.")

    fun routeShape(isStatic: Boolean, objectReceiver: Boolean, returnsUnit: Boolean): Boolean =
        isStatic && objectReceiver && returnsUnit

    /** Recognizes direct DSL calls and Kotlin's synthetic calls that supply default arguments. */
    fun routeDslCall(owner: String, name: String): Boolean =
        owner in Names.dslOwnerInternalNames && name.removeSuffix("\$default") in Names.dslMethodNames

    const val ROOTS_DECLARATION = "katalyst { scanPackages = listOf(...) }"
    const val EMPTY_ROOTS = "scanPackages is empty. Name your application root packages."

    /** Validates and normalizes a set of binary package names. */
    fun roots(packages: Collection<String>): List<String> = packages.onEach { name ->
        require(name.isNotBlank() && name.split('.').all(::isPackageSegment)) {
            "Invalid scanPackages root '$name'. Use a non-blank dot-separated package name."
        }
    }.distinct().sorted()

    private fun isPackageSegment(segment: String): Boolean = segment.isNotEmpty() &&
        Character.isJavaIdentifierStart(segment.codePointAt(0)) &&
        segment.codePoints().allMatch { Character.isJavaIdentifierPart(it) && !Character.isIdentifierIgnorable(it) }

    fun inPackages(binaryName: String, roots: List<String>): Boolean =
        roots.any { binaryName.startsWith("$it.") }

    /** The FIFO Kahn order used for eager registration, including the order of independent nodes. */
    fun <T> topologicalPrefix(nodes: Set<T>, dependencies: (T) -> Set<T>): List<T> {
        val pending = nodes.associateWithTo(linkedMapOf()) { 0 }
        val dependents = mutableMapOf<T, MutableList<T>>()
        for (node in nodes) {
            for (parent in dependencies(node)) {
                if (parent !in nodes) continue
                dependents.getOrPut(parent, ::mutableListOf).add(node)
                pending[node] = pending.getValue(node) + 1
            }
        }

        val ready = ArrayDeque(pending.filterValues { it == 0 }.keys)
        return buildList(nodes.size) {
            while (ready.isNotEmpty()) {
                val node = ready.removeFirst()
                add(node)
                for (dependent in dependents[node].orEmpty()) {
                    val count = pending.getValue(dependent) - 1
                    pending[dependent] = count
                    if (count == 0) ready.addLast(dependent)
                }
            }
        }
    }
}
