package io.github.darkryh.katalyst.discovery.model

import java.io.DataInputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.zip.CRC32

/**
 * Seal for a single-archive deployment (Shadow / fat jar), where application and dependency classes share one jar
 * and the thin-layout comparison of jar names does not apply.
 *
 * The plan is linked against the thin classpath, so the build ([seal], run by the generated plugin wiring after
 * the archive is final) proves the archive holds exactly the class entries the plan was linked against, and that
 * the generated plan and call sites are in it unchanged. Relocation, minimization, exclusions or a different
 * duplicate-class winner change an entry's name, CRC or size and fail that proof. On success the checksum of the
 * archive's raw central directory is written into the archive's end-of-central-directory comment (outside the
 * directory itself, so writing it changes no entry). At boot [verify] re-reads the directory once and compares:
 * any later rewrite of the archive invalidates the seal.
 */
object ArchiveSeal {
    private const val PREFIX = "katalyst-seal:1:"
    private const val BLOCKED = "blocked:"

    /** Returns a one-line outcome. The archive is sealed only when the proof holds. */
    fun seal(archive: File, planDirectory: File): String {
        val plan = planDirectory.resolve(PlanFormat.RESOURCE)
        if (!plan.isFile) return write(archive, PREFIX + BLOCKED + "no plan was generated for this build")
        val data = plan.inputStream().buffered().use { PlanFormat.read(DataInputStream(it)) }
        val reader = ZipDirectoryReader()
        val directory = reader.read(archive) ?: return "not a readable archive"
        val entries = hashMapOf<String, Pair<Long, Long>>()
        directory.forEachEntry { name, crc, size -> entries[name] = crc to size }
        for (file in planDirectory.walkTopDown().filter { it.isFile }) {
            val name = file.relativeTo(planDirectory).invariantSeparatorsPath
            val expected = entries[name]
            if (expected == null || expected.first != checksum(file) || expected.second != file.length()) {
                return write(archive, PREFIX + BLOCKED + "generated entry $name is missing or changed in the archive")
            }
        }
        if (data.classpath.archive.isEmpty()) {
            return write(archive, PREFIX + BLOCKED + data.classpath.archiveNote.ifEmpty { "plan carries no archive digest" })
        }
        val (digest, note) = ClasspathSeal.linkedArchive(listOf(archive), data.javaVersion)
        if (digest != data.classpath.archive) {
            return write(archive, PREFIX + BLOCKED + "archive classes differ from the linked application" +
                " (relocated, minimized, excluded or repackaged)" + note.let { if (it.isEmpty()) "" else "; $it" })
        }
        return write(archive, PREFIX + (reader.read(archive) ?: return "archive became unreadable").fingerprint())
    }

    /** Null when [archive] carries a seal that still matches its central directory, else the reason it cannot be used. */
    fun verify(archive: File): String? {
        val directory = ZipDirectoryReader().read(archive) ?: return "archive is unreadable"
        val comment = String(directory.comment, Charsets.UTF_8)
        return when {
            !comment.startsWith(PREFIX) ->
                "archive carries no Katalyst seal (build it with the Katalyst Gradle plugin and its shadowJar integration)"
            comment.startsWith(PREFIX + BLOCKED) -> "archive was built without a usable plan: " + comment.removePrefix(PREFIX + BLOCKED)
            comment.removePrefix(PREFIX) != directory.fingerprint() -> "archive was modified after it was sealed"
            else -> null
        }
    }

    private fun write(archive: File, comment: String): String {
        val directory = ZipDirectoryReader().read(archive) ?: return "not a readable archive"
        val bytes = comment.toByteArray(Charsets.UTF_8).copyOf(minOf(comment.toByteArray(Charsets.UTF_8).size, 0xFFFF))
        RandomAccessFile(archive, "rw").use { raf ->
            raf.seek(directory.endOffset + 20)
            raf.write(byteArrayOf(bytes.size.toByte(), (bytes.size ushr 8).toByte()))
            raf.write(bytes)
            raf.setLength(directory.endOffset + 22 + bytes.size)
        }
        return if (comment.startsWith(PREFIX + BLOCKED)) "not sealed: " + comment.removePrefix(PREFIX + BLOCKED) else "sealed"
    }

    private fun checksum(file: File): Long = CRC32().apply { update(file.readBytes()) }.value
}
