package io.github.darkryh.katalyst.discovery.model

import java.io.DataInputStream
import java.io.InputStream

/** Limits data consumed as well as aggregate allocations driven by record counts. */
internal class BoundedData(source: InputStream, private val label: String, bytes: Int, private var records: Int) {
    private var remaining = bytes
    val input = DataInputStream(object : InputStream() {
        override fun read(): Int {
            val value = source.read()
            if (value >= 0) require(--remaining >= 0) { "$label exceeds its byte limit" }
            return value
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            require(remaining > 0) { "$label exceeds its byte limit" }
            val count = source.read(buffer, offset, minOf(length, remaining))
            if (count > 0) remaining -= count
            return count
        }
    })

    fun count(): Int = input.readInt().also {
        require(it in 0..records) { "Invalid $label record count: $it exceeds the remaining budget $records" }
        records -= it
    }

    fun bytes(size: Int): ByteArray {
        require(size in 0..remaining) { "Invalid $label payload size: $size" }
        return ByteArray(size).also(input::readFully)
    }

    inline fun <T> list(read: () -> T): List<T> = List(count()) { read() }

    inline fun <T> named(read: () -> T): Map<String, T> = buildMap {
        repeat(this@BoundedData.count()) {
            val key = input.readUTF()
            require(key.isNotBlank() && key !in this) { "Invalid or duplicate $label key '$key'" }
            put(key, read())
        }
    }

    fun complete() {
        require(input.read() == -1) { "Unexpected trailing data in $label" }
    }
}

internal fun <T> List<T>.requireUnique(label: String): Set<T> = toSet().also {
    require(it.size == size) { "Duplicate $label" }
}
