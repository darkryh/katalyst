package io.github.darkryh.katalyst.aot

import io.github.darkryh.katalyst.discovery.model.DiscoveryRules
import io.github.darkryh.katalyst.discovery.model.PackageViewModel
import io.github.darkryh.katalyst.discovery.model.ViewIndex
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.ClassNode

/**
 * Build-side view of the scanned packages. Every discovery query uses the shared [PackageViewModel].
 * The underlying [ViewIndex] is written only for test plans.
 */
internal class PackageView(private val files: ClassFiles, private val roots: List<String>) {
    val index: ViewIndex = buildIndex()
    private val model = PackageViewModel(index, roots)

    fun model(): PackageViewModel = model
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
        val matches = { name: String -> DiscoveryRules.inPackages(name, roots) }
        val names = files.application.flatMap { files.names(it, matches).toList() }.sorted().toCollection(linkedSetOf())
        files.dependencies.forEach { names.addAll(files.names(it, matches)) }
        // Resolve every name against the same ordered classpath used for ancestry and call sites.
        val classes = names.mapNotNull { name ->
            files.facts(name)?.let { ViewIndex.Entry(name, it.parents(), it.annotationNames()) }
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
        return ViewIndex(roots, classes, facts)
    }
}

internal fun ClassNode.annotationNames(): List<String> =
    (visibleAnnotations.orEmpty() + invisibleAnnotations.orEmpty()).map { Type.getType(it.desc).className }
