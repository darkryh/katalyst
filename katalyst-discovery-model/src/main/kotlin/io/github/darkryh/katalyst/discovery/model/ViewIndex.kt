package io.github.darkryh.katalyst.discovery.model

import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.AbstractMap.SimpleImmutableEntry

/**
 * The indexed class facts a plan was linked from, kept so the plan can be re-linked for a narrower set of scan
 * packages at boot without opening a single class file or jar.
 *
 * [classes] is the scanned stream in exactly the order the build fed it to [PackageViewModel] (application classes
 * sorted by name, then each dependency in classpath order): the model's hash sets depend on insertion order for
 * colliding entries, so the order is part of the data. [facts] answers supertype and annotation queries even for
 * ancestors outside the covered packages.
 */
class ViewIndex(
    val roots: List<String>,
    val classes: List<Entry>,
    val facts: Map<String, Facts>,
) {
    /** An eligible class with its binary name, direct supertypes and class-file annotations. */
    class Entry(val name: String, val parents: List<String>, val annotations: List<String>)

    /** First-on-classpath view of a class that is only needed to expand parents: its supertypes and runtime-visible annotations. */
    class Facts(val parents: List<String>, val visibleAnnotations: List<String>)

    companion object {
        const val RESOURCE = "META-INF/katalyst/boot-index.bin"
        private const val VERSION = 3

        fun write(output: DataOutputStream, index: ViewIndex): Unit = with(output) {
            val pool = linkedMapOf<String, Int>()
            fun id(value: String) = pool.getOrPut(value) { pool.size }
            // Pool every string first so the body is plain ints.
            index.roots.forEach(::id)
            index.classes.forEach { entry ->
                id(entry.name); entry.parents.forEach(::id); entry.annotations.forEach(::id)
            }
            index.facts.forEach { (name, facts) ->
                id(name); facts.parents.forEach(::id); facts.visibleAnnotations.forEach(::id)
            }
            writeInt(VERSION)
            writeInt(pool.size)
            pool.keys.forEach(::writeUTF)
            fun ints(values: List<String>) {
                writeInt(values.size)
                values.forEach { writeInt(pool.getValue(it)) }
            }
            ints(index.roots)
            writeInt(index.classes.size)
            index.classes.forEach { entry ->
                writeInt(pool.getValue(entry.name)); ints(entry.parents); ints(entry.annotations)
            }
            writeInt(index.facts.size)
            index.facts.forEach { (name, facts) ->
                writeInt(pool.getValue(name)); ints(facts.parents); ints(facts.visibleAnnotations)
            }
        }

        /** Decodes a bounded index, checking pool references, root coverage and unique identities. */
        fun read(input: DataInputStream): ViewIndex {
            val bounded = BoundedData(input, "view index", 32 * 1024 * 1024, 1_000_000)
            with(bounded.input) {
                require(readInt() == VERSION) { "unsupported view index version" }
                val pool = bounded.list(::readUTF)
                pool.requireUnique("view index string")
                fun string(): String {
                    val id = readInt()
                    require(id in pool.indices) { "Invalid view index string reference $id" }
                    return pool[id]
                }
                fun strings(): List<String> = bounded.list(::string)
                val roots = strings()
                require(roots == DiscoveryRules.roots(roots)) { "Invalid or unordered view index roots" }
                val classes = bounded.list { Entry(string(), strings(), strings()) }
                classes.map { it.name }.requireUnique("view index class")
                require(classes.all { DiscoveryRules.inPackages(it.name, roots) }) { "View index class outside coverage" }
                val facts = buildMap {
                    repeat(bounded.count()) {
                        val name = string()
                        require(name !in this) { "Duplicate view index facts for $name" }
                        put(name, Facts(strings(), strings()))
                    }
                }
                bounded.complete()
                return ViewIndex(roots, classes, facts)
            }
        }

    }
}

/**
 * Name-level equivalent of the runtime scanner's subtype and annotation queries over a [ViewIndex], for the scan
 * packages [roots]. The build and the boot-time re-link run this same code, so the posting sets, their iteration
 * order and the breadth-first traversal (which feeds Kahn's queue and the route/table passes) cannot drift apart.
 */
class PackageViewModel(private val index: ViewIndex, roots: List<String>) {
    private val eligible = index.classes.filter { DiscoveryRules.inPackages(it.name, roots) }.associateBy { it.name }
    private val subtypes: MutableMap<String, MutableSet<String>>
    private val annotations: MutableMap<String, MutableSet<String>>

    init {
        val subtypeEntries = hashSetOf<Map.Entry<String, String>>()
        val annotationEntries = hashSetOf<Map.Entry<String, String>>()
        for (entry in eligible.values) {
            entry.parents.forEach { subtypeEntries += SimpleImmutableEntry(it, entry.name) }
            entry.annotations.forEach { annotationEntries += SimpleImmutableEntry(it, entry.name) }
        }
        subtypes = postings(subtypeEntries)
        annotations = postings(annotationEntries)
        val children = subtypes.values.flatten().toSet()
        val unscanned = subtypes.keys.filter { it != OBJECT && it !in children }
        unscanned.forEach(::expand)
    }

    fun subtypesOf(marker: String): Set<String> = walk(listOf(marker)).filterTo(linkedSetOf()) { it in eligible }

    fun annotatedWith(annotation: String): Set<String> {
        val seeds = annotations[annotation].orEmpty().toList()
        return (seeds + walk(seeds)).filterTo(linkedSetOf()) { it in eligible }
    }

    fun typeNames(): Set<String> =
        (subtypes.keys + subtypes.values.flatten()).filterTo(linkedSetOf()) { it in eligible }

    private fun postings(entries: Set<Map.Entry<String, String>>): MutableMap<String, MutableSet<String>> =
        HashMap<String, MutableSet<String>>().apply {
            entries.forEach { (key, value) -> getOrPut(key, ::hashSetOf).add(value) }
        }

    private fun expand(name: String) {
        val pending = ArrayDeque(listOf(name))
        val expanded = hashSetOf<String>()
        while (pending.isNotEmpty()) {
            val child = pending.removeLast()
            if (!expanded.add(child)) continue
            val facts = index.facts[child] ?: continue
            facts.visibleAnnotations.forEach { annotations.getOrPut(it, ::hashSetOf).add(child) }
            facts.parents.filter { it != OBJECT }.forEach { parent ->
                val present = parent in subtypes
                subtypes.getOrPut(parent, ::hashSetOf).add(child)
                if (!present) pending.addLast(parent)
            }
        }
    }

    private fun walk(seeds: List<String>): Set<String> {
        val keys = ArrayDeque(seeds)
        val result = linkedSetOf<String>()
        while (keys.isNotEmpty()) {
            for (child in subtypes[keys.removeFirst()].orEmpty()) if (result.add(child)) keys.addLast(child)
        }
        return result
    }

    private companion object {
        const val OBJECT = "java.lang.Object"
    }
}
