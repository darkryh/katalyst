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
 * colliding entries, so the order is part of the data. [origins] says, per archive or directory that holds a class of
 * the stream, which package directories it has (package scanning only sees an origin whose root package is an explicit
 * directory entry). [facts] answers the supertype and annotation questions for every class reachable as a supertype
 * of a scanned class, including classes outside the scanned packages.
 */
class ViewIndex(
    val roots: List<String>,
    val origins: List<Origin>,
    val classes: List<Entry>,
    val facts: Map<String, Facts>,
) {
    /** Directory paths (`com/app/x`, no trailing slash) of an origin that are prefixes of scanned class packages. */
    class Origin(val directories: Set<String>)

    /** One scanned class: [name] and [annotations] (visible and invisible) as binary names, supertypes superclass first. */
    class Entry(val name: String, val origin: Int, val parents: List<String>, val annotations: List<String>)

    /** First-on-classpath view of a class that is only needed to expand parents: its supertypes and runtime-visible annotations. */
    class Facts(val parents: List<String>, val visibleAnnotations: List<String>)

    companion object {
        const val RESOURCE = "META-INF/katalyst/boot-index.bin"
        private const val VERSION = 1
        private const val MAX = 4_000_000

        fun write(output: DataOutputStream, index: ViewIndex): Unit = with(output) {
            val pool = linkedMapOf<String, Int>()
            fun id(value: String) = pool.getOrPut(value) { pool.size }
            // Pool every string first so the body is plain ints.
            index.roots.forEach(::id)
            index.origins.forEach { origin -> origin.directories.sorted().forEach(::id) }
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
            writeInt(index.origins.size)
            index.origins.forEach { ints(it.directories.sorted()) }
            writeInt(index.classes.size)
            index.classes.forEach { entry ->
                writeInt(pool.getValue(entry.name)); writeInt(entry.origin); ints(entry.parents); ints(entry.annotations)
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
            val origins = List(count()) { Origin(strings().toCollection(linkedSetOf())) }
            val classes = List(count()) { Entry(pool[readInt()], readInt(), strings(), strings()) }
            val facts = LinkedHashMap<String, Facts>()
            repeat(count()) { facts[pool[readInt()]] = Facts(strings(), strings()) }
            ViewIndex(roots, origins, classes, facts)
        }
    }
}

/**
 * Name-level equivalent of the runtime scanner's subtype and annotation queries over a [ViewIndex], for the scan
 * packages [roots]. The build and the boot-time re-link run this same code, so the posting sets, their iteration
 * order and the breadth-first traversal (which feeds Kahn's queue and the route/table passes) cannot drift apart.
 */
class PackageViewModel(private val index: ViewIndex, private val roots: List<String>) {
    private val subtypes: MutableMap<String, MutableSet<String>>
    private val annotations: MutableMap<String, MutableSet<String>>

    init {
        val paths = roots.map { it.replace('.', '/') }
        val visible = BooleanArray(index.origins.size) { origin -> paths.any { it in index.origins[origin].directories } }
        val subtypeEntries = hashSetOf<Map.Entry<String, String>>()
        val annotationEntries = hashSetOf<Map.Entry<String, String>>()
        for (entry in index.classes) {
            if (!visible[entry.origin] || !DiscoveryRules.inPackages(entry.name, roots)) continue
            entry.parents.forEach { subtypeEntries += SimpleImmutableEntry(it, entry.name) }
            entry.annotations.forEach { annotationEntries += SimpleImmutableEntry(it, entry.name) }
        }
        subtypes = postings(subtypeEntries)
        annotations = postings(annotationEntries)
        val children = subtypes.values.flatten().toSet()
        val unscanned = subtypes.keys.filter { it != OBJECT && it !in children }
        unscanned.forEach(::expand)
    }

    fun subtypesOf(marker: String): Set<String> = walk(listOf(marker))

    fun annotatedWith(annotation: String): Set<String> {
        val seeds = annotations[annotation].orEmpty().toList()
        return (seeds + walk(seeds)).toSet()
    }

    fun typeNames(): Set<String> = (subtypes.keys + subtypes.values.flatten()).toSet()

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
