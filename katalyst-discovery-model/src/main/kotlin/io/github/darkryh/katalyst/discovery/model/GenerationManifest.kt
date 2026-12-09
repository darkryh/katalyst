package io.github.darkryh.katalyst.discovery.model

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask

/** Binds the exact plan and every generated output to one loader origin before application activation. */
object GenerationManifest {
    const val RESOURCE = "META-INF/katalyst/boot-generation.bin"
    private const val VERSION = 1
    private const val MAX_ENTRIES = 16_384
    private const val MAX_ENTRY_BYTES = 32 * 1024 * 1024
    private const val MAX_GENERATION_BYTES = 64 * 1024 * 1024
    private const val SHA256_BYTES = 32
    private val generatedPackage = PlanFormat.GENERATED_PACKAGE.replace('.', '/') + "/"

    /** Paths owned exclusively by the linker. */
    fun reserved(path: String): Boolean =
        path == RESOURCE || path == PlanFormat.RESOURCE || path == ViewIndex.RESOURCE ||
            path.startsWith(generatedPackage) || path.substringAfterLast('/').startsWith(PlanFormat.ACCESS_HELPER_PREFIX)

    /** Writes a deterministic list of exact bytes belonging to this generation. */
    fun write(output: File) {
        val entries = output.walkTopDown().filter(File::isFile).associateBy { it.relativeTo(output).invariantSeparatorsPath }
            .toSortedMap()
        check(entries.size <= MAX_ENTRIES && entries.keys.all(::validEntry) && RESOURCE !in entries) {
            "invalid generated output paths or too many generated files"
        }
        DataOutputStream(output.resolve(RESOURCE).outputStream().buffered()).use { manifest ->
            manifest.writeInt(VERSION)
            manifest.writeInt(PlanFormat.GENERATED_ABI)
            manifest.writeInt(entries.size)
            var remaining = MAX_GENERATION_BYTES
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(8192)
            entries.forEach { (name, file) ->
                val size = file.length()
                check(size in 0..minOf(MAX_ENTRY_BYTES, remaining).toLong()) { "Generated entry $name exceeds the size budget" }
                remaining -= size.toInt()
                manifest.writeUTF(name)
                manifest.writeInt(size.toInt())
                manifest.write(file.inputStream().use { digest(it, size.toInt(), digest, buffer) })
            }
        }
    }

    /** The decoded plan and the class names accepted at its resource origin. */
    class Verified internal constructor(val data: PlanData, val classes: Set<String>, val index: ViewIndex?)

    /** Reads the plan and checks the loader-visible resource for each listed output. */
    fun load(loader: ClassLoader, planUrl: URL): Verified = load(loader, planUrl, parallel = false)

    /** Optionally overlaps the bounded plan decode with its SHA-256 verification. */
    fun load(loader: ClassLoader, planUrl: URL, parallel: Boolean): Verified {
        val prefix = planUrl.toExternalForm().removeSuffix(PlanFormat.RESOURCE)
        fun resource(name: String): URL {
            val url = checkNotNull(loader.getResource(name)) { "generation entry $name is missing" }
            check(url.toExternalForm() == prefix + name) { "generation entry $name is outside the plan origin" }
            return url
        }
        val entries = resource(RESOURCE).openStream().buffered().use(::read)
        val planEntry = checkNotNull(entries[PlanFormat.RESOURCE]) { "generation manifest has no plan entry" }
        val bytes = planUrl.openStream().use { input -> entryBytes(input, PlanFormat.RESOURCE, planEntry) }
        fun verifyPlan(): MessageDigest = MessageDigest.getInstance("SHA-256").also {
            verifyDigest(bytes, PlanFormat.RESOURCE, planEntry, it)
        }
        fun decodePlan() = DataInputStream(bytes.inputStream()).use(PlanFormat::read)
        val digest: MessageDigest
        val plan: PlanData
        if (parallel && bytes.size >= 128 * 1024) {
            val verification = FutureTask(::verifyPlan)
            Thread(verification, "katalyst-plan-digest").apply { isDaemon = true }.start()
            val decoded = runCatching(::decodePlan)
            digest = try {
                verification.get()
            } catch (failure: ExecutionException) {
                throw checkNotNull(failure.cause)
            }
            plan = decoded.getOrThrow()
        } else {
            digest = verifyPlan()
            plan = decodePlan()
        }
        validateEntries(plan, entries.keys)
        val buffer = ByteArray(8192)
        var index: ViewIndex? = null
        for ((name, entry) in entries) {
            if (name == PlanFormat.RESOURCE) continue
            resource(name).openStream().use { input ->
                if (name == ViewIndex.RESOURCE) {
                    val indexBytes = entryBytes(input, name, entry)
                    verifyDigest(indexBytes, name, entry, digest)
                    index = DataInputStream(indexBytes.inputStream()).use(ViewIndex::read)
                } else {
                    check(digest(input, entry.size, digest, buffer).contentEquals(entry.digest)) {
                        "generation entry $name differs from its manifest"
                    }
                }
            }
        }
        return Verified(plan, entries.keys.filter { it.endsWith(".class") }
            .mapTo(hashSetOf()) { it.removeSuffix(".class").replace('/', '.') }, index)
    }

    /** Origin of a loader-visible plan resource. */
    fun origin(url: URL): File = when (url.protocol) {
        "jar" -> File(URI(url.toExternalForm().substringAfter("jar:").substringBeforeLast("!/"))).absoluteFile.normalize()
        "file" -> generateSequence(File(url.toURI())) { it.parentFile }
            .drop(PlanFormat.RESOURCE.count { it == '/' } + 1).first().absoluteFile.normalize()
        else -> error("unsupported plan URL protocol ${url.protocol}")
    }

    private class Entry(val size: Int, val digest: ByteArray)

    private fun read(source: InputStream): Map<String, Entry> {
        val bounded = BoundedData(source, "generation manifest", 4 * 1024 * 1024, MAX_ENTRIES)
        with(bounded.input) {
            require(readInt() == VERSION) { "unsupported generation manifest version" }
            PlanFormat.checkGeneratedAbi(readInt())
            var remaining = MAX_GENERATION_BYTES
            val entries = bounded.named {
                val size = readInt()
                require(size in 0..minOf(MAX_ENTRY_BYTES, remaining)) { "Invalid generation entry size: $size" }
                remaining -= size
                Entry(size, bounded.bytes(SHA256_BYTES))
            }
            require(entries.keys.all(::validEntry)) { "Invalid generation entry path" }
            bounded.complete()
            return entries
        }
    }

    private fun validateEntries(plan: PlanData, names: Set<String>) {
        check(PlanFormat.CALL_SITES.replace('.', '/') + ".class" in names) { "generation manifest has no call sites" }
        check((ViewIndex.RESOURCE in names) == plan.testPlan) { "generation manifest has the wrong view index" }
        check(plan.configBinders.all { it == PlanFormat.NO_CALL_SITE } ||
            PlanFormat.CONFIG_BINDERS.replace('.', '/') + ".class" in names) { "generation manifest has no config binders" }
    }

    private fun validEntry(path: String): Boolean =
        path == PlanFormat.RESOURCE || path == ViewIndex.RESOURCE ||
            (path.endsWith(".class") && path.removeSuffix(".class").split('/').all { part ->
                part.isNotEmpty() && Character.isJavaIdentifierStart(part.first()) && part.all(Character::isJavaIdentifierPart)
            })

    private fun entryBytes(input: InputStream, name: String, entry: Entry): ByteArray {
        val bytes = input.readNBytes(entry.size)
        check(bytes.size == entry.size && input.read() == -1) {
            "generation entry $name differs from its manifest"
        }
        return bytes
    }

    private fun verifyDigest(bytes: ByteArray, name: String, entry: Entry, digest: MessageDigest) {
        check(digest.digest(bytes).contentEquals(entry.digest)) { "generation entry $name differs from its manifest" }
    }

    private fun digest(input: InputStream, size: Int, digest: MessageDigest, buffer: ByteArray): ByteArray {
        var remaining = size
        while (remaining > 0) {
            val count = input.read(buffer, 0, minOf(buffer.size, remaining))
            check(count > 0) { "generation entry is shorter than declared" }
            remaining -= count
            digest.update(buffer, 0, count)
        }
        check(input.read() == -1) { "generation entry is longer than declared" }
        return digest.digest()
    }
}
