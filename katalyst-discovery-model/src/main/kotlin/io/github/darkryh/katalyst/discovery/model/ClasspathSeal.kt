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

        fun compute(app: List<File>, dependencies: List<File>, roots: List<String>): ClasspathSeal {
            val application = sortedMapOf<String, Long>()
            app.forEach { file -> entries(file, roots).forEach { (name, crc) -> application.putIfAbsent(name, crc) } }
            return ClasspathSeal(fingerprint(application), signatures(dependencies, roots))
        }

        /**
         * Signatures in classpath order. Opening hundreds of jars is dominated by per-file system calls, which run
         * in parallel on a few short-lived threads (the calling thread takes a share too).
         */
        private fun signatures(files: List<File>, roots: List<String>): List<String> {
            val result = arrayOfNulls<String>(files.size)
            val workers = if (files.size < PARALLEL_THRESHOLD) 1 else
                (Runtime.getRuntime().availableProcessors() - 1).coerceIn(1, MAX_WORKERS)
            var failure: Throwable? = null
            fun share(worker: Int) {
                try {
                    val reader = ZipDirectoryReader()
                    for (index in worker until files.size step workers) result[index] = dependencySignature(files[index], roots, reader)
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

        private fun dependencySignature(file: File, roots: List<String>, reader: ZipDirectoryReader): String = when {
            file.isFile -> "${file.name}:${file.length()}" + (reader.read(file)?.let { ":" + it.fingerprint() }.orEmpty())
            file.isDirectory -> "dir:" + fingerprint(entries(file, roots))
            else -> "missing:${file.name}"
        }

        /**
         * Digest of every linked class entry (name, CRC-32, size) of [files] in classpath order (first wins) and of
         * which scanned root packages are visible as directory entries. Build-time only. Returns the digest and,
         * when one archive cannot reproduce the plan's package view, the reason (digest is then empty).
         */
        fun linkedArchive(files: List<File>, roots: List<String>): Pair<String, String> {
            val entries = java.util.TreeMap<String, Long>()
            val visible = BooleanArray(roots.size)
            val hidden = mutableListOf<String>()
            val reader = ZipDirectoryReader()
            val rootPaths = roots.map { it.replace('.', '/') }
            for (file in files) {
                val names = mutableListOf<String>()
                val local = java.util.TreeMap<String, Long>()
                val localVisible = BooleanArray(roots.size)
                if (file.isDirectory) {
                    rootPaths.forEachIndexed { index, path -> localVisible[index] = file.resolve(path).isDirectory }
                    file.walkTopDown().filter { it.isFile }.forEach { candidate ->
                        val name = candidate.relativeTo(file).invariantSeparatorsPath
                        if (isClass(name)) local[name] = (crc(candidate) shl 32) or (candidate.length() and 0xFFFFFFFFL)
                    }
                } else if (file.isFile) {
                    val directory = reader.read(file) ?: return "" to "${file.name} is not a readable archive"
                    directory.forEachEntry { name, crc, size ->
                        if (isClass(name)) local[name] = (crc shl 32) or (size and 0xFFFFFFFFL)
                        rootPaths.forEachIndexed { index, path ->
                            if (name == path || name == "$path/") localVisible[index] = true
                        }
                    }
                }
                names += local.keys
                if (roots.isNotEmpty() && localVisible.none { it } && names.any {
                        DiscoveryRules.inPackages(it.removeSuffix(".class").replace('/', '.'), roots)
                    }) hidden += file.name
                localVisible.forEachIndexed { index, value -> if (value) visible[index] = true }
                local.forEach { (name, value) -> entries.putIfAbsent(name, value) }
            }
            if (hidden.isNotEmpty()) {
                return "" to "classes under the scanned packages in ${hidden.joinToString()} are not visible to " +
                    "package scanning on the thin classpath but would be in a single archive"
            }
            val digest = MessageDigest.getInstance("SHA-256")
            entries.forEach { (name, value) ->
                digest.update(name.toByteArray(Charsets.UTF_8))
                digest.update(0)
                for (shift in 0..56 step 8) digest.update((value ushr shift).toByte())
            }
            visible.forEach { digest.update(if (it) 1 else 0) }
            return HexFormat.of().formatHex(digest.digest()) to ""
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

        private fun entries(file: File, roots: List<String>): Map<String, Long> {
            val result = linkedMapOf<String, Long>()
            val packages = roots.map { it.replace('.', '/') }
            if (file.isDirectory) {
                packages.filter { file.resolve(it).isDirectory }.forEach { result["$it/"] = 0 }
                file.walkTopDown().filter { it.isFile }.forEach { candidate ->
                    val name = candidate.relativeTo(file).invariantSeparatorsPath
                    if (isClass(name)) {
                        val crc = crc(candidate)
                        result[name] = crc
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
