package io.github.darkryh.katalyst.tui.attach

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** Discovery reads only descriptors that can matter, so a run directory full of dead runs stays cheap. */
class RunDiscoveryTest {
    private val dir: File = Files.createTempDirectory("katalyst-run").toFile()

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private fun descriptor(pid: Long, app: String = "app-$pid") = File(dir, "$pid.json").writeText(
        """{"appName":"$app","pid":$pid,"katalystVersion":"t","host":"127.0.0.1","telemetryPort":1,"wsToken":"x","startedAtEpochMs":0,"status":"READY"}""",
    )

    @Test
    fun `descriptors of dead processes are skipped without being read`() {
        descriptor(10)
        descriptor(11)
        // A dead process's file is never opened: make it unreadable garbage to prove it.
        File(dir, "99.json").writeText("not json — and never read")
        val read = mutableListOf<Long>()
        val found = RunDiscovery.discover(dir = dir, isAlive = { pid -> read += pid; pid != 99L })

        assertEquals(listOf(10L, 11L), found.map { it.pid })
        assertEquals(setOf(10L, 11L, 99L), read.toSet(), "liveness is checked from the file name")
    }

    @Test
    fun `the embedded inspector reads only its host's descriptor`() {
        (1L..50L).forEach { descriptor(it) }
        assertEquals(listOf(7L), RunDiscovery.discover(onlyPid = 7, dir = dir, isAlive = { true }).map { it.pid })
        assertEquals(emptyList(), RunDiscovery.discover(onlyPid = 777, dir = dir, isAlive = { true }))
    }

    @Test
    fun `diagnostics can still list dead descriptors`() {
        descriptor(5)
        assertEquals(listOf(5L), RunDiscovery.discover(includeDead = true, dir = dir, isAlive = { false }).map { it.pid })
        assertEquals(emptyList(), RunDiscovery.discover(dir = dir, isAlive = { false }))
    }
}
