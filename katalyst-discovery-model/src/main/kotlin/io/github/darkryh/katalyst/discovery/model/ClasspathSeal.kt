package io.github.darkryh.katalyst.discovery.model

import java.io.File
import java.security.MessageDigest
import java.util.HexFormat
import java.util.jar.Attributes
import java.util.jar.JarFile
import java.util.zip.CRC32
import java.util.zip.ZipFile

/**
 * Relocatable fingerprints of the classpath a plan was linked against.
 *
 * The application part (the module's own class directories) is a content fingerprint of every class entry. Each
 * dependency jar is sealed by its file name, its length and a 64-bit checksum of its raw zip central directory
 * (which holds the CRC-32, sizes and timestamps of every entry), so a rebuilt jar with the same name and size is
 * detected; the directory is read with one positioned read per jar and never inflated (see [ZipDirectoryReader]).
 * A dependency directory is sealed by content.
 *
 * [archive] is only meaningful for a single-archive (shadow / fat jar) deployment: the digest of every class
 * entry the plan was linked against, which the build compares with the final archive before sealing it (see
 * [ArchiveSeal]); [archiveNote] says why it is empty when the linked classes cannot be reproduced in one archive.
 * Neither is part of the thin-layout comparison ([matches]).
 */
data class ClasspathSeal(
    val application: String,
    val dependencies: List<String>,
    val archive: String = "",
    val archiveNote: String = "",
) {
    fun matches(other: ClasspathSeal): Boolean = application == other.application && dependencies == other.dependencies

    companion object {
        private const val PARALLEL_THRESHOLD = 32
        private const val MAX_WORKERS = 4

        fun compute(app: List<File>, dependencies: List<File>, javaVersion: Int): ClasspathSeal {
            val application = sortedMapOf<String, Long>()
            app.forEach { file ->
                classEntries(file, javaVersion) { name, crc, _ -> application.putIfAbsent(name, crc) }
            }
            return ClasspathSeal(fingerprint(application), signatures(dependencies, javaVersion))
        }

        /**
         * Signatures in classpath order. Opening hundreds of jars is dominated by per-file system calls, which run
         * in parallel on a few short-lived threads (the calling thread takes a share too).
         */
        private fun signatures(files: List<File>, javaVersion: Int): List<String> {
            val result = arrayOfNulls<String>(files.size)
            val workers = if (files.size < PARALLEL_THRESHOLD) 1 else
                (Runtime.getRuntime().availableProcessors() - 1).coerceIn(1, MAX_WORKERS)
            var failure: Throwable? = null
            fun share(worker: Int) {
                try {
                    val reader = ZipDirectoryReader()
                    for (index in worker until files.size step workers) result[index] = dependencySignature(files[index], javaVersion, reader)
                } catch (e: Throwable) {
                    failure = e
                }
            }
            val threads = (1 until workers).map { worker ->
                Thread({ share(worker) }, "katalyst-seal-$worker").also { it.isDaemon = true; it.start() }
            }
            share(0)
            threads.forEach(Thread::join)
            failure?.let { throw it }
            return result.map { checkNotNull(it) }
        }

        private fun dependencySignature(file: File, javaVersion: Int, reader: ZipDirectoryReader): String = when {
            file.isFile -> "${file.name}:${file.length()}" + (reader.read(file)?.let { ":" + it.fingerprint() }.orEmpty())
            file.isDirectory -> {
                val entries = sortedMapOf<String, Long>()
                classEntries(file, javaVersion) { name, crc, _ -> entries[name] = crc }
                "dir:" + fingerprint(entries)
            }
            else -> "missing:${file.name}"
        }

        /**
         * Digest of the effective class entries (name, CRC-32, size) at the selected JVM feature version.
         * The first definition in classpath order wins. Used at build time to qualify a single archive.
         */
        fun linkedArchive(files: List<File>, javaVersion: Int): Pair<String, String> {
            val entries = sortedMapOf<String, Long>()
            for (file in files) {
                try {
                    classEntries(file, javaVersion) { name, crc, size ->
                        entries.putIfAbsent(name, (crc shl 32) or (size and 0xFFFFFFFFL))
                    }
                } catch (_: java.io.IOException) {
                    return "" to "${file.name} is not a readable archive"
                }
            }
            val digest = MessageDigest.getInstance("SHA-256")
            entries.forEach { (name, value) ->
                digest.update(name.toByteArray(Charsets.UTF_8))
                digest.update(0)
                for (shift in 0..56 step 8) digest.update((value ushr shift).toByte())
            }
            return HexFormat.of().formatHex(digest.digest()) to ""
        }

        private fun classEntries(file: File, javaVersion: Int, visit: (String, Long, Long) -> Unit) {
            if (file.isDirectory) {
                file.walkTopDown().filter { it.isFile }.forEach { candidate ->
                    val name = candidate.relativeTo(file).invariantSeparatorsPath
                    if (isClass(name)) visit(name, crc(candidate), candidate.length())
                }
            } else if (file.isFile) {
                JarFile(file, false, ZipFile.OPEN_READ, Runtime.Version.parse(javaVersion.toString())).use { jar ->
                    jar.versionedStream().use { stream ->
                        stream.map { it.name }.filter(::isClass).distinct().forEach { name ->
                            val winner = jar.getJarEntry(name)
                            visit(name, winner.crc, winner.size)
                        }
                    }
                }
            }
        }

        private fun crc(file: File): Long {
            val crc = CRC32()
            file.inputStream().use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    crc.update(buffer, 0, count)
                }
            }
            return crc.value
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

        private fun isClass(name: String): Boolean = name.endsWith(".class") && !name.startsWith("META-INF/") &&
            name.substringAfterLast('/') != "module-info.class" &&
            !name.startsWith(PlanFormat.GENERATED_PACKAGE.replace('.', '/') + "/") &&
            !name.substringAfterLast('/').startsWith(PlanFormat.ACCESS_HELPER_PREFIX)

        /** CRC-32 and Adler-32 of every (name, CRC-32) pair; native checksums keep security-provider start-up off the boot path. */
        private fun fingerprint(entries: Map<String, Long>): String {
            val crc = CRC32()
            val adler = java.util.zip.Adler32()
            val word = ByteArray(4)
            entries.forEach { (name, value) ->
                val bytes = name.toByteArray(Charsets.UTF_8)
                crc.update(bytes); adler.update(bytes)
                for (shift in 0..24 step 8) word[shift / 8] = (value ushr shift).toByte()
                crc.update(word); adler.update(word)
                crc.update(0); adler.update(0)
            }
            return java.lang.Long.toHexString(crc.value) + "-" + java.lang.Long.toHexString(adler.value) + "." + entries.size
        }
    }
}
