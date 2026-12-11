package io.github.darkryh.katalyst.discovery.model

import java.io.File
import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.HexFormat
import java.util.StringTokenizer
import java.util.jar.Attributes
import java.util.jar.JarFile
import java.util.zip.CRC32
import java.util.zip.ZipFile

/**
 * Relocatable identity of the effective classpath. Loose classes are checked by content. JAR seals cover ZIP entry
 * metadata, including the manifest, and replay only qualified manifest edges in JVM search order. They detect stale
 * deployments cheaply. Package qualification reads executable payloads. Deployments requiring artifact integrity
 * must verify a trusted digest or signature before launching and keep the verified artifacts immutable.
 */
data class ClasspathSeal(
    val application: String,
    val dependencies: List<String>,
    val archive: String = "",
    val archiveNote: String = "",
    val applicationEntries: List<String> = emptyList(),
    val applicationPayload: String = "",
    val manifestEdges: Map<String, List<String>> = emptyMap(),
    /** Link-time paths for diagnostics, in dependency order. Runtime identity uses [dependencies]. */
    val dependencyLabels: List<String> = emptyList(),
) {
    fun matches(other: ClasspathSeal): Boolean =
        application == other.application && applicationEntries == other.applicationEntries && applicationPayload == other.applicationPayload &&
            dependencies == other.dependencies && manifestEdges == other.manifestEdges

    /** The effective app prefix and ordered dependencies used by both discovery and package qualification. */
    class Linked internal constructor(val app: List<File>, val dependencies: List<File>, val seal: ClasspathSeal)

    /**
     * Verifies the effective launch classpath and the actual origin of the selected plan. A thin package can
     * replace the linked loose application outputs with the single archive qualified by [ArchiveSeal.sealThin].
     */
    fun verify(entries: List<File>, planOrigin: File, javaVersion: Int, gradleTestWorker: Boolean = false) {
        val prepared = if (gradleTestWorker) {
            val raw = entries.map(::real).distinct().filter(::isLaunchInput)
            // Gradle's worker bootstrap is test infrastructure. Its manifest supplies the test JVM's explicit inputs.
            val worker = raw.firstOrNull()?.takeIf { it.name == "gradle-worker.jar" }
            val inputs = if (worker == null) raw else manifestLinks(worker).map { manifestTarget(worker, it) } + raw.drop(1)
            PreparedClasspath(signatures(inputs))
        } else prepareLaunch(entries)
        verify(prepared, planOrigin, javaVersion)
    }

    /** Checks the prepared explicit inputs and resolves the qualified manifest closure. */
    fun verify(prepared: PreparedClasspath, planOrigin: File, javaVersion: Int) {
        val origin = real(planOrigin)
        val inputs = prepared.signatures.keys.toList()
        val thin = inputs.firstOrNull() == origin && prepared.signatures.getValue(origin).startsWith(JAR_PREFIX) &&
            applicationEntries.none { it.startsWith(JAR_PREFIX) }
        val packageEdges = if (thin) ArchiveSeal.thinEdges(origin, application, javaVersion) else emptyList()
        if (thin) {
            // A thin package links only archives, so a directory is an unlinked overlay. It has no classes, which
            // is all its signature records, but it must still obey the overlay rules the other launches apply.
            inputs.filter { it.isDirectory && prepared.signatures.getValue(it) == EMPTY_DIRECTORY }.forEach { overlay ->
                ResourceOverlay.rejection(overlay)?.let { reason ->
                    error("Thin package classpath extras must be resource-only directories: $reason")
                }
            }
        }
        val expanded = if (manifestEdges.isNotEmpty() || packageEdges.isNotEmpty()) prepared.signatures.toMutableMap() else null
        val signatures = expanded ?: prepared.signatures
        val effective = if (expanded == null) {
            inputs
        } else {
            val reader = ZipDirectoryReader()
            expand(inputs) { file ->
                val identity = expanded.getOrPut(file) { signature(file, reader) }
                if (thin && file == origin) packageEdges else manifestEdges[identity].orEmpty()
            }
        }.filter { signatures.getValue(it) != EMPTY_DIRECTORY }

        // Application entries already omit directories without classes. Compare dependencies on the same basis.
        val appCount = if (thin) 1 else applicationEntries.size
        val app = effective.take(appCount)
        val actualDependencies = effective.drop(appCount)
        val actual = actualDependencies.map(signatures::getValue)
        val expected = dependencies.filterNot { it == EMPTY_DIRECTORY }
        check(actual == expected) {
            val labels = dependencyLabels.filterIndexed { index, _ -> dependencies.getOrNull(index) != EMPTY_DIRECTORY }
            mismatch("dependency", expected, actual, actualDependencies, labels)
        }
        check(if (thin) app == listOf(origin) else app.map(signatures::getValue) == applicationEntries) {
            if (thin) {
                "runtime classpath differs from the linked application outputs: expected $origin, found $app"
            } else {
                mismatch("application output", applicationEntries, app.map(signatures::getValue), app)
            }
        }
        check(origin in app || (origin in inputs && signatures[origin] == EMPTY_DIRECTORY &&
            inputs.indexOf(origin) <= inputs.indexOfFirst { it in effective.drop(appCount) }.let { if (it < 0) inputs.size else it })) {
            "plan origin is outside the application classpath"
        }
    }

    private fun mismatch(
        kind: String,
        expected: List<String>,
        actual: List<String>,
        paths: List<File>,
        labels: List<String> = emptyList(),
    ): String {
        val commonSize = minOf(expected.size, actual.size)
        val index = (0 until commonSize).firstOrNull { expected[it] != actual[it] } ?: commonSize
        return buildString {
            appendLine("runtime classpath differs from the linked application at $kind ${index + 1}")
            for (entry in maxOf(0, index - 3) until minOf(maxOf(expected.size, actual.size), index + 4)) {
                val expectedLabel = expected.getOrNull(entry)?.let { signature ->
                    labels.getOrNull(entry) ?: if (signature.startsWith(JAR_PREFIX)) {
                        signature.removePrefix(JAR_PREFIX).substringBefore(':')
                    } else {
                        "<classes directory>"
                    }
                } ?: "<added entry>"
                val actualPath = paths.getOrNull(entry)?.path ?: "<missing entry>"
                val marker = if (entry == index) ">" else " "
                appendLine("$marker ${entry + 1}. expected $expectedLabel | actual $actualPath")
            }
        }.trimEnd()
    }

    /** Explicit inputs sealed independently of plan decoding for one launch. */
    class PreparedClasspath internal constructor(internal val signatures: Map<File, String>)

    companion object {
        private const val PARALLEL_THRESHOLD = 32
        private const val MAX_WORKERS = 4
        private const val JAR_PREFIX = "jar:"
        private const val EMPTY_DIRECTORY = "dir:empty"

        /** Resolves aliases and seals the JVM's explicit launch entries in parallel. */
        fun prepareLaunch(entries: List<File>): PreparedClasspath = PreparedClasspath(signatures(entries, launch = true))

        private fun real(file: File): File =
            runCatching { file.canonicalFile }.getOrElse { file.absoluteFile.normalize() }

        private fun isLaunchInput(file: File): Boolean = file.name.endsWith(".jar", ignoreCase = true) || file.exists()

        fun compute(app: List<File>, dependencies: List<File>, javaVersion: Int): ClasspathSeal =
            link(app, dependencies, javaVersion).seal

        /** Records every local manifest edge and rejects inputs whose effective search order cannot be qualified. */
        fun link(app: List<File>, dependencies: List<File>, javaVersion: Int): Linked {
            val application = app.map { it.absoluteFile.normalize() }.distinct()
            val links = mutableMapOf<File, List<String>>()
            val effective = expand(application + dependencies.map { it.absoluteFile.normalize() }) { file ->
                manifestLinks(file).also { if (it.isNotEmpty()) links[file] = it }
            }
            val signatures = signatures(effective)
            val appEntries = effective.filter { it in application }
            val runtime = effective.filterNot { it in application }
            check(effective == appEntries + runtime) { "manifest Class-Path puts a dependency before an application output" }
            return Linked(
                appEntries, runtime,
                ClasspathSeal(
                    application = applicationDigest(appEntries, javaVersion),
                    dependencies = runtime.map(signatures::getValue),
                    applicationEntries = appEntries.map(signatures::getValue).filterNot { it == EMPTY_DIRECTORY },
                    manifestEdges = links.entries.associate { (file, edges) -> signatures.getValue(file) to edges },
                    dependencyLabels = runtime.map(::dependencyLabel),
                ),
            )
        }

        /** A short display label for a dependency on the linked classpath, without an absolute path. */
        fun dependencyLabel(file: File): String = if (file.isDirectory) {
            file.toPath().normalize().toList().takeLast(4).joinToString("/")
        } else file.name

        /** Parses manifests during linking and package qualification. */
        internal fun manifestLinks(file: File): List<String> = when {
            file.isDirectory -> emptyList()
            file.isFile -> JarFile(file, false).use { jar ->
                val value = jar.manifest?.mainAttributes?.getValue(Attributes.Name.CLASS_PATH).orEmpty()
                StringTokenizer(value).toList().map { it as String }
            }
            else -> error("classpath input is missing: $file")
        }

        /** Resolves URL-relative edges. A directory URL must end with a slash, as it does for the JVM. */
        internal fun manifestTarget(parent: File, edge: String): File {
            val reference = try {
                URI(edge)
            } catch (failure: IllegalArgumentException) {
                throw IllegalArgumentException("unsupported manifest Class-Path entry '$edge' in $parent", failure)
            } catch (failure: java.net.URISyntaxException) {
                throw IllegalArgumentException("unsupported manifest Class-Path entry '$edge' in $parent", failure)
            }
            require(!reference.isAbsolute && reference.rawAuthority == null && reference.rawQuery == null &&
                reference.rawFragment == null && !reference.path.startsWith('/') && '\\' !in reference.path &&
                !Regex("%2f|%5c", RegexOption.IGNORE_CASE).containsMatchIn(edge)) {
                "unsupported manifest Class-Path entry '$edge' in $parent"
            }
            val target = File(parent.toURI().resolve(reference)).normalize()
            check(if (edge.endsWith('/')) target.isDirectory else target.isFile) {
                "manifest Class-Path target '$edge' in $parent is missing or has the wrong file type"
            }
            return target
        }

        private fun expand(entries: List<File>, edges: (File) -> List<String>): List<File> {
            val pending = ArrayDeque(entries)
            val seen = linkedSetOf<File>()
            while (pending.isNotEmpty()) {
                val file = pending.removeFirst()
                if (!seen.add(file)) continue
                edges(file).asReversed().forEach { pending.addFirst(manifestTarget(file, it)) }
            }
            return seen.toList()
        }

        private fun signatures(files: List<File>, launch: Boolean = false): Map<File, String> {
            val paths = arrayOfNulls<File>(files.size)
            val result = arrayOfNulls<String>(files.size)
            val failures = arrayOfNulls<Exception>(files.size)
            val workers = if (files.size < PARALLEL_THRESHOLD) 1 else
                (Runtime.getRuntime().availableProcessors() - 1).coerceIn(1, MAX_WORKERS)
            fun share(worker: Int) {
                val reader = ZipDirectoryReader()
                for (index in worker until files.size step workers) {
                    try {
                        val file = if (launch) real(files[index]) else files[index]
                        if (launch && !isLaunchInput(file)) continue
                        paths[index] = file
                        result[index] = signature(file, reader)
                    } catch (failure: Exception) {
                        failures[index] = failure
                        return
                    }
                }
            }
            val threads = (1 until workers).map { worker ->
                Thread({ share(worker) }, "katalyst-seal-$worker").also { it.isDaemon = true; it.start() }
            }
            share(0)
            threads.forEach(Thread::join)
            failures.firstNotNullOfOrNull { it }?.let { throw it }
            val signatures = LinkedHashMap<File, String>(paths.size)
            for (index in paths.indices) {
                val path = paths[index] ?: continue
                signatures.putIfAbsent(path, checkNotNull(result[index]))
            }
            return signatures
        }

        private fun signature(file: File, reader: ZipDirectoryReader): String = when {
            file.isFile -> {
                val directory = reader.read(file) ?: error("classpath archive is unreadable: $file")
                "$JAR_PREFIX${file.name}:${file.length()}:${directory.fingerprint()}"
            }
            file.isDirectory -> {
                val digest = MessageDigest.getInstance("SHA-256")
                val entries = looseClasses(file)
                if (entries.isEmpty()) EMPTY_DIRECTORY else "dir:" + entries.entries.joinedDigest(digest) { it.value.readBytes() }
            }
            else -> error("classpath input is missing: $file")
        }

        /** Digest of the effective executable class bytes at the selected Java feature, in first-winner order. */
        fun linkedArchive(files: List<File>, javaVersion: Int): Pair<String, String> {
            val entries = sortedMapOf<String, ByteArray>()
            val digest = MessageDigest.getInstance("SHA-256")
            for (file in files) {
                try {
                    if (file.isDirectory) {
                        looseClasses(file).forEach { (name, classFile) ->
                            if (name !in entries) entries[name] = digest.digest(classFile.readBytes())
                        }
                    } else {
                        jar(file, javaVersion).use { jar ->
                            jar.versionedStream().use { stream ->
                                stream.filter { ordinaryClass(it.name) }.forEach { entry ->
                                    if (entry.name !in entries) {
                                        entries[entry.name] = jar.getInputStream(entry).use {
                                            checkedDigest(it, entry.size, entry.crc, digest)
                                        }
                                    }
                                }
                            }
                        }
                    }
                } catch (failure: IOException) {
                    return "" to "${file.name} has unreadable class bytes: ${failure.message}"
                }
            }
            return entries.entries.joinedDigest(digest) { it.value } to ""
        }

        /** Entry metadata shared by an exploded application and its thin JAR. */
        internal fun applicationDigest(files: List<File>, javaVersion: Int): String {
            val entries = sortedMapOf<String, Pair<Long, Long>>()
            for (file in files) {
                if (file.isDirectory) {
                    looseClasses(file).forEach { (name, payload) ->
                        if (name !in entries) {
                            val crc = CRC32().apply { update(payload.readBytes()) }
                            entries[name] = crc.value to payload.length()
                        }
                    }
                } else {
                    jar(file, javaVersion).use { jar ->
                        jar.versionedStream().use { stream ->
                            stream.filter { ordinaryClass(it.name) }.forEach { entries.putIfAbsent(it.name, it.crc to it.size) }
                        }
                    }
                }
            }
            val digest = MessageDigest.getInstance("SHA-256")
            return entries.entries.joinedDigest(digest) {
                java.nio.ByteBuffer.allocate(16).putLong(it.value.first).putLong(it.value.second).array()
            }
        }

        private fun <V> Set<Map.Entry<String, V>>.joinedDigest(
            digest: MessageDigest, bytes: (Map.Entry<String, V>) -> ByteArray,
        ): String {
            // The callback may use the same digest for an entry. Keep the aggregate state separate.
            val aggregate = MessageDigest.getInstance(digest.algorithm)
            for (entry in this) {
                aggregate.update(entry.key.toByteArray(Charsets.UTF_8))
                aggregate.update(0)
                aggregate.update(digest.digest(bytes(entry)))
            }
            return HexFormat.of().formatHex(aggregate.digest())
        }

        private fun looseClasses(root: File): Map<String, File> =
            root.walkTopDown().filter { it.isFile }.map { it.relativeTo(root).invariantSeparatorsPath to it }
                .filter { ordinaryClass(it.first) }.toMap(sortedMapOf())

        internal fun jar(file: File, javaVersion: Int): JarFile =
            JarFile(file, false, ZipFile.OPEN_READ, Runtime.Version.parse(javaVersion.toString()))

        internal fun ordinaryClass(name: String): Boolean =
            name.endsWith(".class") && !name.startsWith("META-INF/") &&
                name.substringAfterLast('/') != "module-info.class" && !GenerationManifest.reserved(name)
    }
}

internal fun checkedDigest(
    input: java.io.InputStream, size: Long, crc: Long, digest: MessageDigest, buffer: ByteArray = ByteArray(8192),
): ByteArray {
    val integrity = CRC32()
    var length = 0L
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        digest.update(buffer, 0, count)
        integrity.update(buffer, 0, count)
        length += count
    }
    if (length != size || integrity.value != crc) throw IOException("ZIP entry payload does not match its CRC or size")
    return digest.digest()
}
