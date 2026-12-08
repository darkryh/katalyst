package io.github.darkryh.katalyst.aot

import io.github.darkryh.katalyst.conventions.KatalystConventions as Names
import io.github.darkryh.katalyst.discovery.model.DiscoveryRules
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import java.util.AbstractMap.SimpleImmutableEntry

/**
 * Name-level equivalent of BootClasspathIndex's subtype and annotation queries. Build the
 * same posting sets and breadth-first traversal so the original category iteration feeds Kahn's
 * queue and the deferred/route/table passes in the same order.
 */
internal class PackageView(private val files: ClassFiles, private val roots: List<String>) {
    private val subtypeEntries = hashSetOf<Map.Entry<String, String>>()
    private val annotationEntries = hashSetOf<Map.Entry<String, String>>()
    private val subtypes: MutableMap<String, MutableSet<String>>
    private val annotations: MutableMap<String, MutableSet<String>>

    init {
        val application = files.application.filter { file -> roots.any { files.rootVisible(file, it) } }
        val dependencies = files.dependencies.filter { file -> roots.any { files.rootVisible(file, it) } }
        // Gradle jars write the application class entries in reproducible path order. Other
        // artifacts contribute their own zip entry order. An empty URL view on the system loader
        // has no URLs even when ClasspathHelper falls back to forClassLoader().
        (application.asSequence().flatMap { file -> files.classes(file, ::matches) }.sortedBy { it.name } +
            dependencies.asSequence().flatMap { file -> files.classes(file, ::matches) }).forEach { node ->
            val name = node.name.binaryName()
            node.parents().forEach { subtypeEntries += SimpleImmutableEntry(it, name) }
            node.annotationNames().forEach { annotationEntries += SimpleImmutableEntry(it, name) }
        }
        subtypes = postings(subtypeEntries)
        annotations = postings(annotationEntries)
        val children = subtypes.values.flatten().toSet()
        val unscanned = subtypes.keys.filter { it != "java.lang.Object" && it !in children }
        unscanned.forEach(::expand)
    }

    fun subtypesOf(marker: String): Set<String> = walk(listOf(marker))
    fun annotatedWith(annotation: String): Set<String> {
        val seeds = annotations[annotation].orEmpty().toList()
        return (seeds + walk(seeds)).toSet()
    }
    fun typeNames(): Set<String> = (subtypes.keys + subtypes.values.flatten()).toSet()

    fun isConcrete(name: String): Boolean =
        files.facts(name)?.let { it.access and (Opcodes.ACC_ABSTRACT or Opcodes.ACC_INTERFACE) == 0 } == true

    fun isComponent(name: String): Boolean {
        val node = files.facts(name) ?: return false
        return isConcrete(name) && node.access and Opcodes.ACC_SYNTHETIC == 0 && canonical(node)
    }

    private fun canonical(node: ClassNode): Boolean {
        if (node.outerClass != null) return false
        val entry = node.innerClasses.firstOrNull { it.name == node.name } ?: return true
        return entry.innerName != null && (entry.outerName == null ||
            files.facts(entry.outerName.binaryName())?.let(::canonical) == true)
    }

    private fun matches(name: String): Boolean = DiscoveryRules.inPackages(name, roots)

    private fun postings(entries: Set<Map.Entry<String, String>>): MutableMap<String, MutableSet<String>> =
        HashMap<String, MutableSet<String>>().apply {
            entries.forEach { (key, value) -> getOrPut(key, ::hashSetOf).add(value) }
        }

    private fun expand(name: String) {
        val node = files.facts(name) ?: return
        // Reflections uses live annotations for expansion, as opposed to classfile annotations
        // on classes found in the scanned URLs.
        node.visibleAnnotations.orEmpty().forEach { annotation ->
            annotations.getOrPut(org.objectweb.asm.Type.getType(annotation.desc).className, ::hashSetOf).add(name)
        }
        node.parents().filter { it != "java.lang.Object" }.forEach { parent ->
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
}

internal fun ClassNode.annotationNames(): List<String> =
    (visibleAnnotations.orEmpty() + invisibleAnnotations.orEmpty()).map { org.objectweb.asm.Type.getType(it.desc).className }
