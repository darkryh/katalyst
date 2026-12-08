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
        private const val VERSION = 2
        private const val MAX = 4_000_000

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

        fun read(input: DataInputStream): ViewIndex = with(input) {
            require(readInt() == VERSION) { "unsupported view index version" }
            val size = readInt()
            require(size in 0..MAX) { "invalid view index pool: $size" }
            val pool = Array(size) { readUTF() }
            fun count(): Int = readInt().also { require(it in 0..MAX) { "invalid view index count: $it" } }
            fun strings(): List<String> = List(count()) { pool[readInt()] }
            val roots = strings()
            val classes = List(count()) { Entry(pool[readInt()], strings(), strings()) }
            val facts = LinkedHashMap<String, Facts>()
            repeat(count()) { facts[pool[readInt()]] = Facts(strings(), strings()) }
            ViewIndex(roots, classes, facts)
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
        val facts = index.facts[name] ?: return
        // Expansion sees live annotations, as opposed to the class-file annotations of scanned classes.
        facts.visibleAnnotations.forEach { annotations.getOrPut(it, ::hashSetOf).add(name) }
        facts.parents.filter { it != OBJECT }.forEach { parent ->
            val present = parent in subtypes
            subtypes.getOrPut(parent, ::hashSetOf).add(name)
            if (!present) expand(parent)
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
