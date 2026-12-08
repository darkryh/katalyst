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
    private val facts = mutableMapOf<String, ClassNode?>()
    private val closures = mutableMapOf<String, Set<String>>()

    fun rootVisible(file: File, root: String): Boolean {
        val path = root.replace('.', '/')
        return when {
            file.isDirectory -> file.resolve(path).isDirectory
            file.isFile -> jar(file).getJarEntry(path) != null
            else -> false
        }
    }

    fun classes(file: File, filter: (String) -> Boolean): Sequence<ClassNode> = when {
        file.isDirectory -> file.walkTopDown().filter(File::isFile).map { path ->
            path.relativeTo(file).invariantSeparatorsPath
        }.sorted().filter { eligibleClass(it, filter) }.map { path ->
            file.resolve(path).inputStream().use(::ClassReader).read()
        }
        file.isFile -> jar(file).versionedStream().use { stream ->
            stream.filter { !it.isDirectory && eligibleClass(it.name, filter) }
                .map { jar(file).getInputStream(it).use(::ClassReader).read() }.toList().asSequence()
        }
        else -> emptySequence()
    }

    fun facts(name: String): ClassNode? {
        if (name in facts) return facts[name]
        val path = name.replace('.', '/') + ".class"
        val reader = entries.firstNotNullOfOrNull { file ->
            if (file.isDirectory) {
                file.resolve(path).takeIf(File::isFile)?.inputStream()?.use(::ClassReader)
            } else if (file.isFile) {
                val jar = jar(file)
                jar.getJarEntry(path)?.let { jar.getInputStream(it).use(::ClassReader) }
            } else null
        } ?: ClassLoader.getPlatformClassLoader().getResourceAsStream(path)?.use(::ClassReader)
        return reader?.read().also { facts[name] = it }
    }

    /** Raw class file bytes, resolved in classpath order like [facts]. */
    fun bytes(name: String): ByteArray? {
        val path = name.replace('.', '/') + ".class"
        return entries.firstNotNullOfOrNull { file ->
            if (file.isDirectory) {
                file.resolve(path).takeIf(File::isFile)?.readBytes()
            } else if (file.isFile) {
                val jar = jar(file)
                jar.getJarEntry(path)?.let { jar.getInputStream(it).use { input -> input.readBytes() } }
            } else null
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

    private fun eligibleClass(path: String, filter: (String) -> Boolean): Boolean =
        path.endsWith(".class") && path.substringAfterLast('/') !in setOf("module-info.class", "package-info.class") &&
            !path.startsWith("META-INF/") && filter(path.removeSuffix(".class").binaryName())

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
