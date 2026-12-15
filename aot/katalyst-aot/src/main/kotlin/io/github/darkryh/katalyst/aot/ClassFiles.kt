package io.github.darkryh.katalyst.aot

import io.github.darkryh.katalyst.discovery.model.GenerationManifest
import org.objectweb.asm.ClassReader
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import java.io.File
import java.net.URI
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import java.util.jar.JarFile
import java.util.zip.ZipFile

/** Ordered class resolution, including parents outside the package view. */
internal class ClassFiles(
    val application: List<File>,
    val dependencies: List<File>,
    javaVersion: Int,
    platformHome: File? = null,
) : AutoCloseable {
    private val platform = platformHome?.let { PlatformClasses(it, javaVersion) }
    private val reusedBytes = mutableMapOf<String, ByteArray>()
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
    fun bytes(name: String, reuse: Boolean = false): ByteArray? {
        reusedBytes[name]?.let { return it }
        val path = name.replace('.', '/') + ".class"
        val bytes = (if (platform == null) ClassLoader.getPlatformClassLoader()
            .getResourceAsStream(path)?.use { it.readBytes() } else platform.bytes(path)) ?: entries.firstNotNullOfOrNull { file ->
            val bytes = if (file.isDirectory) {
                file.resolve(path).takeIf(File::isFile)?.readBytes()
            } else if (file.isFile) {
                val jar = jar(file)
                jar.getJarEntry(path)?.let { jar.getInputStream(it).use { input -> input.readBytes() } }
            } else null
            if (bytes != null) origins[name] = file
            bytes
        }
        if (reuse && bytes != null) rememberBytes(name, bytes)
        return bytes
    }

    fun isPlatform(name: String): Boolean {
        val path = name.internalName() + ".class"
        return platform?.contains(path) ?: (ClassLoader.getPlatformClassLoader().getResource(path) != null)
    }

    fun entryBytes(entry: File, name: String): ByteArray {
        val path = name.internalName() + ".class"
        if (entry.isDirectory) return entry.resolve(path).readBytes()
        val jar = jar(entry)
        return jar.getInputStream(jar.getJarEntry(path)).use { it.readBytes() }
    }

    fun rememberBytes(name: String, bytes: ByteArray) {
        reusedBytes[name] = bytes
    }

    fun containsResource(path: String): Boolean = entries.any { file ->
        if (file.isDirectory) file.resolve(path).isFile else jar(file).getJarEntry(path) != null
    }

    fun checkReservedPaths() {
        for (file in entries) {
            val paths = if (file.isDirectory) file.walkTopDown().filter(File::isFile)
                .map { it.relativeTo(file).invariantSeparatorsPath }
            else jar(file).entries().asSequence().filterNot { it.isDirectory }.map { it.name }
            val reserved = paths.firstOrNull { path ->
                GenerationManifest.reserved(path.removePrefix("META-INF/versions/").let {
                    if (it != path) it.substringAfter('/') else it
                })
            }
            check(reserved == null) { "Classpath input $file contains reserved generated entry $reserved" }
        }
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

    override fun close() {
        try {
            jars.values.forEach(JarFile::close)
        } finally {
            platform?.close()
        }
    }
}

internal fun ClassNode.parents(): List<String> = (listOfNotNull(superName) + interfaces).map(String::binaryName)
internal fun String.binaryName(): String = replace('/', '.')
internal fun String.internalName(): String = replace('.', '/')

private fun ClassReader.read(): ClassNode = ClassNode(Opcodes.ASM9).also { node ->
    accept(node, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES or
        if (className.endsWith("Kt")) 0 else ClassReader.SKIP_CODE)
}

/** Uses the selected toolchain's runtime image even when Gradle itself runs on a different JDK. */
internal class PlatformClasses(home: File, feature: Int) : AutoCloseable {
    private val image = run {
        val release = Properties().apply { home.resolve("release").inputStream().use(::load) }
        val version = release.getProperty("JAVA_VERSION").trim('"')
        require(Runtime.Version.parse(version).feature() == feature) {
            "Selected JDK $home has feature ${Runtime.Version.parse(version).feature()}, expected $feature"
        }
        FileSystems.newFileSystem(URI.create("jrt:/"), mapOf("java.home" to home.absolutePath))
    }
    private val packages = mutableMapOf<String, List<Path>>()

    fun contains(path: String): Boolean = resolve(path) != null

    fun bytes(path: String): ByteArray? = resolve(path)?.let(Files::readAllBytes)

    private fun resolve(path: String): Path? {
        val packageName = path.substringBeforeLast('/', "").replace('/', '.')
        if (packageName.isEmpty()) return null
        val modules = packages.getOrPut(packageName) {
            val location = image.getPath("/packages", packageName)
            if (!Files.isDirectory(location)) emptyList() else Files.list(location).use { modules ->
                modules.map { image.getPath("/modules", it.fileName.toString()) }.sorted().toList()
            }
        }
        return modules.firstNotNullOfOrNull { module ->
            module.resolve(path).takeIf(Files::isRegularFile)
        }
    }

    override fun close() = image.close()
}
