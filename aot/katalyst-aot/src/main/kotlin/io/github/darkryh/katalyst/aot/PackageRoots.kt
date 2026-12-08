package io.github.darkryh.katalyst.aot

import io.github.darkryh.katalyst.discovery.model.DiscoveryRules
import org.objectweb.asm.ClassReader
import org.objectweb.asm.Opcodes.*
import org.objectweb.asm.tree.AbstractInsnNode
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.IntInsnNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.TypeInsnNode
import org.objectweb.asm.tree.VarInsnNode
import java.io.File

/** Recognizes the straight-line JVM vararg emitted for literal scanPackages calls. */
internal object PackageRoots {
    private const val APPLICATION_BUILDER = "io/github/darkryh/katalyst/di/KatalystApplicationBuilder"
    private const val TEST_BUILDER = "io/github/darkryh/katalyst/testing/core/KatalystTestEnvironmentBuilder"

    fun detect(application: List<File>): List<String>? = views(application)?.singleOrNull()

    /**
     * Every literal root of every `scanPackages` call, merged. A test source set may scan different packages per test;
     * the plan covers the union and each boot is re-linked for the packages it actually asks for.
     */
    fun detectUnion(application: List<File>): List<String>? =
        views(application)?.takeIf { it.isNotEmpty() }?.flatten()?.let(DiscoveryRules::roots)

    private fun views(application: List<File>): Set<List<String>>? {
        val views = mutableSetOf<List<String>>()
        for (root in application) {
            if (!root.isDirectory) continue
            for (file in root.walkTopDown().filter { it.isFile && it.extension == "class" }) {
                val bytes = file.readBytes()
                // Avoid walking code in classes that have no reference to the DSL method.
                val text = bytes.toString(Charsets.ISO_8859_1)
                if (!text.contains("scanPackages") && !text.contains(TEST_BUILDER)) continue
                val node = ClassNode()
                ClassReader(bytes).accept(node, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
                for (method in node.methods) for (instruction in method.instructions) {
                    if (instruction !is MethodInsnNode) continue
                    val application = instruction.name == "scanPackages" && instruction.owner == APPLICATION_BUILDER
                    val test = instruction.name == "scan" && instruction.owner == TEST_BUILDER
                    if (!application && !test) continue
                    // A test environment can also scan an Iterable; only literal arrays can be read.
                    if (test && instruction.desc != "([Ljava/lang/String;)L$TEST_BUILDER;") return null
                    val roots = readArray(instruction.previous) ?: return null
                    if (roots.any { it.isBlank() }) return null
                    views += DiscoveryRules.roots(roots)
                }
            }
        }
        return views
    }

    private fun readArray(last: AbstractInsnNode): List<String>? {
        val local = (last as? VarInsnNode)?.takeIf { it.opcode == ALOAD }?.`var`
        var cursor: AbstractInsnNode? = if (local != null) last.previous else last
        val elements = mutableMapOf<Int, String>()
        while (cursor?.opcode == AASTORE) {
            val literal = (cursor.previous as? LdcInsnNode)?.cst as? String ?: return null
            val index = integer(cursor.previous.previous) ?: return null
            val array = cursor.previous.previous.previous
            if (local == null && array.opcode != DUP) return null
            if (local != null && (array.opcode != ALOAD || (array as VarInsnNode).`var` != local)) return null
            if (elements.put(index, literal) != null) return null
            cursor = array.previous
        }
        if (local != null) {
            if (cursor !is VarInsnNode || cursor.opcode != ASTORE || cursor.`var` != local) return null
            cursor = cursor.previous
        }
        if (cursor !is TypeInsnNode || cursor.opcode != ANEWARRAY || cursor.desc != "java/lang/String") return null
        val length = integer(cursor.previous) ?: return null
        if (length != elements.size || elements.keys.any { it !in 0 until length }) return null
        return List(length) { elements.getValue(it) }
    }

    private fun integer(node: AbstractInsnNode?): Int? = when (node?.opcode) {
        in ICONST_0..ICONST_5 -> node!!.opcode - ICONST_0
        BIPUSH, SIPUSH -> (node as IntInsnNode).operand
        LDC -> (node as LdcInsnNode).cst as? Int
        else -> null
    }
}
