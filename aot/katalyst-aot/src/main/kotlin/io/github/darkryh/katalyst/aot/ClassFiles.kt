package io.github.darkryh.katalyst.aot

import org.objectweb.asm.ClassReader
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import java.io.File
import java.util.jar.JarFile
import java.util.zip.ZipFile

/** Ordered class resolution, including parents outside the package view. */
internal class ClassFiles(
    val application: List<File>,
    val dependencies: List<File>,
    javaVersion: Int,
) : AutoCloseable {
    private val version = Runtime.Version.parse(javaVersion.toString())
    private val entries = (application + dependencies).distinct()
    private val jars = linkedMapOf<File, JarFile>()
    private val origins = mutableMapOf<String, File>()
    private val facts = mutableMapOf<String, ClassNode?>()
    private val closures = mutableMapOf<String, Set<String>>()

    /** Binary names in this classpath entry, using the selected JVM's multi-release view. */
    fun names(file: File, filter: (String) -> Boolean): Sequence<String> {
        val paths = when {
            file.isDirectory -> file.walkTopDown().filter(File::isFile).map {
                it.relativeTo(file).invariantSeparatorsPath
            }.sorted()
            file.isFile -> jar(file).versionedStream().use { stream ->
                stream.filter { !it.isDirectory && it.name.endsWith(".class") }.map { it.name }.toList().asSequence()
            }
            else -> emptySequence()
        }
        return paths.filter(::eligibleClass).map { it.removeSuffix(".class").binaryName() }.filter(filter)
    }

    fun facts(name: String): ClassNode? {
        if (name in facts) return facts[name]
        val node = bytes(name)?.let { ClassReader(it).read() }
        check(node == null || name == node.name.binaryName()) { "Class file for $name declares ${node?.name}" }
        return node.also { facts[name] = it }
    }

    /** Relocatable source of a discovered class for the exported graph. */
    fun artifact(name: String): String? = origins[name]?.let { origin ->
        if (origin in application && origin.isDirectory) "application classes" else origin.name
    }

    /** Raw class file bytes, resolved in classpath order like [facts]. */
    fun bytes(name: String): ByteArray? {
        val path = name.replace('.', '/') + ".class"
        return entries.firstNotNullOfOrNull { file ->
            val bytes = if (file.isDirectory) {
                file.resolve(path).takeIf(File::isFile)?.readBytes()
            } else if (file.isFile) {
                val jar = jar(file)
                jar.getJarEntry(path)?.let { jar.getInputStream(it).use { input -> input.readBytes() } }
            } else null
            if (bytes != null) origins[name] = file
            bytes
        } ?: ClassLoader.getPlatformClassLoader().getResourceAsStream(path)?.use { it.readBytes() }
    }

    fun ancestors(name: String): Set<String> = closures.getOrPut(name) {
        val pending = ArrayDeque(facts(name)?.parents().orEmpty())
        buildSet {
            while (pending.isNotEmpty()) {
                val parent = pending.removeFirst()
                if (add(parent)) pending.addAll(facts(parent)?.parents().orEmpty())
            }
        }
    }

    private fun eligibleClass(path: String): Boolean =
        path.endsWith(".class") && path.substringAfterLast('/') !in setOf("module-info.class", "package-info.class") &&
            !path.startsWith("META-INF/")

    private fun jar(file: File): JarFile = jars.getOrPut(file) {
        JarFile(file, false, ZipFile.OPEN_READ, version)
    }

    override fun close() = jars.values.forEach(JarFile::close)
}

internal fun ClassNode.parents(): List<String> = (listOfNotNull(superName) + interfaces).map(String::binaryName)
internal fun String.binaryName(): String = replace('/', '.')
internal fun String.internalName(): String = replace('.', '/')

private fun ClassReader.read(): ClassNode = ClassNode(Opcodes.ASM9).also { node ->
    accept(node, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES or
        if (className.endsWith("Kt")) 0 else ClassReader.SKIP_CODE)
}
