package io.github.darkryh.katalyst.discovery.model

import java.io.File
import java.io.RandomAccessFile
import java.util.zip.CRC32

/**
 * The raw central directory of a zip/jar archive: its bytes, and the end-of-central-directory comment.
 *
 * Reading it costs one positioned read per archive and never inflates or allocates per-entry objects, which is
 * what makes sealing hundreds of dependency jars at boot cheap. [bytes] is only valid until the next call to
 * [ZipDirectoryReader.read] on the same reader.
 */
class ZipCentralDirectory internal constructor(
    val bytes: ByteArray,
    val size: Int,
    /** File offset of the end-of-central-directory record. */
    val endOffset: Long,
    val comment: ByteArray,
) {
    /** CRC-32 of the raw directory bytes (which hold every entry's name, CRC-32, sizes and timestamps), with its length. */
    fun fingerprint(): String =
        java.lang.Long.toHexString(CRC32().apply { update(bytes, 0, size) }.value) + "." + Integer.toHexString(size)

    /** Calls [action] for every entry with its name, CRC-32 and uncompressed size. */
    inline fun forEachEntry(action: (name: String, crc: Long, size: Long) -> Unit) {
        var offset = 0
        while (offset + FIXED <= size && u32(offset).toInt() == CENTRAL_SIGNATURE) {
            val nameLength = u16(offset + 28)
            val extraLength = u16(offset + 30)
            val commentLength = u16(offset + 32)
            action(String(bytes, offset + FIXED, nameLength, Charsets.UTF_8), u32(offset + 16), u32(offset + 24))
            offset += FIXED + nameLength + extraLength + commentLength
        }
    }

    fun u16(at: Int): Int = (bytes[at].toInt() and 0xFF) or ((bytes[at + 1].toInt() and 0xFF) shl 8)
    fun u32(at: Int): Long = (u16(at).toLong()) or (u16(at + 2).toLong() shl 16)

    companion object {
        const val FIXED = 46
        const val CENTRAL_SIGNATURE = 0x02014b50
    }
}

/** Reads [ZipCentralDirectory] values, reusing one buffer across archives. */
class ZipDirectoryReader {
    private var buffer = ByteArray(1 shl 16)
    private val end = ByteArray(END_FIXED)

    /** Returns null when [file] is not a readable zip archive. Zip64 archives are supported. */
    fun read(file: File): ZipCentralDirectory? = try {
        RandomAccessFile(file, "r").use { raf -> parse(raf) }
    } catch (_: java.io.IOException) {
        null
    }

    private fun parse(raf: RandomAccessFile): ZipCentralDirectory? {
        val length = raf.length()
        if (length < END_FIXED) return null
        var tailSize = END_FIXED
        raf.seek(length - tailSize)
        raf.readFully(end, 0, END_FIXED)
        var tail = end
        var position = if (le32(tail, 0) == END_SIGNATURE && le16(tail, 20) == 0) 0 else -1
        if (position < 0) {
            tailSize = minOf(length, (END_FIXED + 0xFFFF).toLong()).toInt()
            tail = readAt(raf, length - tailSize, tailSize)
            position = (tailSize - END_FIXED downTo 0).firstOrNull {
                le32(tail, it) == END_SIGNATURE && it + END_FIXED + le16(tail, it + 20) == tailSize
            } ?: return null
        }
        val endOffset = length - tailSize + position
        val comment = if (tailSize == END_FIXED) EMPTY else tail.copyOfRange(position + END_FIXED, tailSize)
        var directorySize = le32(tail, position + 12)
        var directoryOffset = le32(tail, position + 16)
        if (directorySize == 0xFFFFFFFFL || directoryOffset == 0xFFFFFFFFL) {
            if (endOffset < LOCATOR_SIZE) return null
            val locator = readAt(raf, endOffset - LOCATOR_SIZE, LOCATOR_SIZE)
            if (le32(locator, 0) != ZIP64_LOCATOR_SIGNATURE.toLong()) return null
            val zip64End = le64(locator, 8)
            val record = readAt(raf, zip64End, ZIP64_END_FIXED)
            if (le32(record, 0) != ZIP64_END_SIGNATURE.toLong()) return null
            directorySize = le64(record, 40)
            directoryOffset = le64(record, 48)
        }
        if (directorySize !in 0..Int.MAX_VALUE.toLong() || directoryOffset + directorySize > endOffset) return null
        val size = directorySize.toInt()
        if (buffer.size < size) buffer = ByteArray(maxOf(size, buffer.size * 2))
        raf.seek(directoryOffset)
        raf.readFully(buffer, 0, size)
        if (size > 0 && le32(buffer, 0) != ZipCentralDirectory.CENTRAL_SIGNATURE.toLong()) return null
        return ZipCentralDirectory(buffer, size, endOffset, comment)
    }

    private fun readAt(raf: RandomAccessFile, offset: Long, size: Int): ByteArray {
        val bytes = ByteArray(size)
        raf.seek(offset)
        raf.readFully(bytes)
        return bytes
    }

    private fun le16(b: ByteArray, at: Int) = (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)
    private fun le32(b: ByteArray, at: Int): Long = le16(b, at).toLong() or (le16(b, at + 2).toLong() shl 16)
    private fun le64(b: ByteArray, at: Int): Long = le32(b, at) or (le32(b, at + 4) shl 32)

    private companion object {
        const val END_FIXED = 22
        val EMPTY = ByteArray(0)
        const val END_SIGNATURE = 0x06054b50L
        const val ZIP64_LOCATOR_SIGNATURE = 0x07064b50
        const val ZIP64_END_SIGNATURE = 0x06064b50
        const val LOCATOR_SIZE = 20
        const val ZIP64_END_FIXED = 56
    }
}
