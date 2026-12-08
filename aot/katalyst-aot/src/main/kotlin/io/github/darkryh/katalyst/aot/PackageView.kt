package io.github.darkryh.katalyst.aot

import io.github.darkryh.katalyst.discovery.model.DiscoveryRules
import io.github.darkryh.katalyst.discovery.model.PackageViewModel
import io.github.darkryh.katalyst.discovery.model.ViewIndex
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.ClassNode
import java.io.File

/**
 * Build-side view of the scanned packages. Class files are read once into a [ViewIndex] (which is also written next to
 * the plan for boot-time re-linking); every query is answered by the shared [PackageViewModel].
 */
internal class PackageView(private val files: ClassFiles, private val roots: List<String>) {
    val index: ViewIndex = buildIndex()
    private val model = PackageViewModel(index, roots)

    fun model(): PackageViewModel = model
    fun subtypesOf(marker: String): Set<String> = model.subtypesOf(marker)
    fun annotatedWith(annotation: String): Set<String> = model.annotatedWith(annotation)
    fun typeNames(): Set<String> = model.typeNames()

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

    private fun buildIndex(): ViewIndex {
        val paths = roots.map { it.replace('.', '/') }
        val matches = { name: String -> DiscoveryRules.inPackages(name, roots) }
        val origins = mutableListOf<ViewIndex.Origin>()
        fun collect(file: File): Pair<Int, List<ClassNode>> {
            val nodes = files.classes(file, matches).toList()
            val directories = linkedSetOf<String>()
            for (path in paths) if (files.rootVisible(file, path.replace('/', '.'))) directories += path
            val checked = hashSetOf<String>()
            for (node in nodes) {
                if (!checked.add(node.name.substringBeforeLast('/', ""))) continue
                val parts = node.name.substringBeforeLast('/', "").split('/')
                for (end in 1..parts.size) {
                    val candidate = parts.take(end).joinToString("/")
                    if (paths.any { candidate == it || candidate.startsWith("$it/") } &&
                        files.rootVisible(file, candidate.replace('/', '.'))
                    ) directories += candidate
                }
            }
            origins += ViewIndex.Origin(directories)
            return origins.size - 1 to nodes
        }
        val stream = mutableListOf<Pair<Int, ClassNode>>()
        val application = files.application.flatMap { file -> collect(file).let { (id, nodes) -> nodes.map { id to it } } }
        stream += application.sortedBy { it.second.name }
        for (file in files.dependencies) collect(file).let { (id, nodes) -> nodes.forEach { stream += id to it } }
        val classes = stream.map { (origin, node) ->
            ViewIndex.Entry(node.name.binaryName(), origin, node.parents(), node.annotationNames())
        }
        val facts = linkedMapOf<String, ViewIndex.Facts>()
        val pending = ArrayDeque(classes.flatMap { it.parents })
        val seen = hashSetOf<String>()
        while (pending.isNotEmpty()) {
            val name = pending.removeFirst()
            if (name == "java.lang.Object" || !seen.add(name)) continue
            val node = files.facts(name) ?: continue
            facts[name] = ViewIndex.Facts(node.parents(), node.visibleAnnotations.orEmpty()
                .map { Type.getType(it.desc).className })
            pending.addAll(node.parents())
        }
        return ViewIndex(roots, origins, classes, facts)
    }
}

internal fun ClassNode.annotationNames(): List<String> =
    (visibleAnnotations.orEmpty() + invisibleAnnotations.orEmpty()).map { org.objectweb.asm.Type.getType(it.desc).className }
