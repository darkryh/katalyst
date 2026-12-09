package io.github.darkryh.katalyst.telemetry.transport

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** A starting backend clears the descriptors killed backends left behind, and nothing else. */
class PruneDeadDescriptorsTest {
    private val dir: File = Files.createTempDirectory("katalyst-run").toFile()

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    @Test
    fun `only other, dead pid descriptors are deleted`() {
        listOf("1.json", "2.json", "3.json", "42.json", "notes.json", "4.txt").forEach { File(dir, it).writeText("{}") }
        val alive = setOf(2L)

        val removed = pruneDeadDescriptors(dir, selfPid = 42, isAlive = { it in alive })

        assertEquals(2, removed)
        assertEquals(setOf("2.json", "42.json", "notes.json", "4.txt"), dir.list()!!.toSet())
    }

    @Test
    fun `a missing directory is not an error`() {
        assertEquals(0, pruneDeadDescriptors(File(dir, "absent"), selfPid = 1, isAlive = { false }))
    }
}
