package io.github.darkryh.katalyst.discovery.model

import java.io.File
import java.security.MessageDigest
import java.util.HexFormat
import java.util.jar.Attributes
import java.util.jar.JarFile
import java.util.zip.CRC32

/**
 * Relocatable fingerprints of the classpath a plan was linked against.
 *
 * The application part (the module's own class directories) is a content fingerprint of every class entry. Each
 * dependency is sealed by its file name and length (directories by content): reading the central directory of
 * every dependency jar cost ~85 ms on a 200-jar application, and a published dependency cannot change its classes
 * without changing its version, name or size.
 */
data class ClasspathSeal(val application: String, val dependencies: List<String>) {
    companion object {
        fun compute(app: List<File>, dependencies: List<File>, roots: List<String>): ClasspathSeal {
            val application = sortedMapOf<String, Long>()
            app.forEach { file -> entries(file, roots).forEach { (name, crc) -> application.putIfAbsent(name, crc) } }
            return ClasspathSeal(fingerprint(application), dependencies.map { dependencySignature(it, roots) })
        }

        private fun dependencySignature(file: File, roots: List<String>): String = when {
            file.isFile -> "${file.name}:${file.length()}"
            file.isDirectory -> "dir:" + fingerprint(entries(file, roots))
            else -> "missing:${file.name}"
        }

        /**
         * Splits the launch classpath into the application part and the last [dependencyCount] entries without
         * opening any dependency jar. Returns null when the shape is not a plain explicit classpath (thin-jar
         * manifest `Class-Path` launch, duplicates), in which case [launchClasspath] must be used.
         */
        fun launchSplit(dependencyCount: Int): Pair<List<File>, List<File>>? {
            val raw = System.getProperty("java.class.path").split(File.pathSeparator).map { File(it.ifEmpty { "." }) }
            val head = raw.size - dependencyCount
            if (head <= 0) return null
            val app = chase(raw.take(head))
            if (app.size != head) return null
            return app to raw.drop(head)
        }

        /** Manifest entries are also part of the effective search path for a thin java -jar launch. */
        fun launchClasspath(): List<File> =
            chase(System.getProperty("java.class.path").split(File.pathSeparator).map { File(it.ifEmpty { "." }) })

        private fun chase(entries: List<File>): List<File> = buildList {
            val seen = mutableSetOf<File>()
            fun addFile(file: File) {
                val canonical = file.canonicalFile
                if (!seen.add(canonical)) return
                add(canonical)
                if (!canonical.isFile) return
                val links = JarFile(canonical, false).use { it.manifest?.mainAttributes?.getValue(Attributes.Name.CLASS_PATH) }
                links.orEmpty().split(' ').filter(String::isNotBlank).forEach { path ->
                    addFile(File(canonical.toURI().resolve(path)))
                }
            }
            entries.forEach(::addFile)
        }

        private fun entries(file: File, roots: List<String>): Map<String, Long> {
            val result = linkedMapOf<String, Long>()
            val packages = roots.map { it.replace('.', '/') }
            if (file.isDirectory) {
                packages.filter { file.resolve(it).isDirectory }.forEach { result["$it/"] = 0 }
                file.walkTopDown().filter { it.isFile }.forEach { candidate ->
                    val name = candidate.relativeTo(file).invariantSeparatorsPath
                    if (isClass(name)) {
                        val crc = CRC32()
                        candidate.inputStream().use { input ->
                            val buffer = ByteArray(8192)
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                crc.update(buffer, 0, count)
                            }
                        }
                        result[name] = crc.value
                    }
                }
            } else if (file.isFile) {
                JarFile(file, false).use { jar ->
                    val iterator = jar.entries()
                    while (iterator.hasMoreElements()) {
                        val entry = iterator.nextElement()
                        if (isClass(entry.name)) result[entry.name] = entry.crc
                    }
                    // A jar with classes but no explicit directory entries is invisible to the
                    // explicit package view, even when those classes can be loaded normally.
                    packages.filter { jar.getJarEntry(it) != null }.forEach { result["$it/"] = 0 }
                    if (jar.isMultiRelease) result["Multi-Release"] = 1
                }
            }
            return result
        }

        private fun isClass(name: String): Boolean = name.endsWith(".class") &&
            !name.startsWith(PlanFormat.GENERATED_PACKAGE.replace('.', '/') + "/") &&
            !name.substringAfterLast('/').startsWith(PlanFormat.ACCESS_HELPER_PREFIX)

        private fun fingerprint(entries: Map<String, Long>): String {
            val digest = MessageDigest.getInstance("SHA-256")
            entries.forEach { (name, crc) ->
                digest.update(name.toByteArray(Charsets.UTF_8))
                digest.update(0)
                for (shift in 0..24 step 8) digest.update((crc ushr shift).toByte())
            }
            return HexFormat.of().formatHex(digest.digest())
        }
    }
}
