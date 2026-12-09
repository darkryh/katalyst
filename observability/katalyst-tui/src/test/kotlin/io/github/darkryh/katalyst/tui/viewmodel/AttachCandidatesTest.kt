package io.github.darkryh.katalyst.tui.viewmodel

import io.github.darkryh.katalyst.telemetry.model.DescriptorStatus
import io.github.darkryh.katalyst.telemetry.model.RunDescriptor
import io.github.darkryh.katalyst.tui.attach.RunDiscovery
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AttachCandidatesTest {
    private fun descriptor(pid: Long, status: DescriptorStatus = DescriptorStatus.READY) = RunDescriptor(
        appName = "app-$pid", pid = pid, katalystVersion = "test", host = "127.0.0.1",
        telemetryPort = 1, wsToken = "t", startedAtEpochMs = 0, status = status,
    )

    @Test
    fun `the embedded inspector only ever considers its own process`() {
        val found = listOf(descriptor(10), descriptor(20), descriptor(30))
        assertEquals(listOf(20L), attachCandidates(found, preferredPid = 20, previousPid = 10).map { it.pid })
    }

    @Test
    fun `before its own descriptor appears the embedded inspector waits instead of showing another backend`() {
        val found = listOf(descriptor(10), descriptor(30))
        assertEquals(emptyList(), attachCandidates(found, preferredPid = 20, previousPid = null))
    }

    @Test
    fun `standalone tries the previous selection first then every other backend`() {
        val found = listOf(descriptor(10), descriptor(20), descriptor(30))
        assertEquals(listOf(20L, 10L, 30L), attachCandidates(found, preferredPid = null, previousPid = 20).map { it.pid })
        assertEquals(listOf(10L, 20L, 30L), attachCandidates(found, preferredPid = null, previousPid = null).map { it.pid })
    }

    @Test
    fun `stopped descriptors and descriptors of dead processes are not probed`() {
        val found = listOf(
            descriptor(10),
            descriptor(20, DescriptorStatus.STOPPED),
            descriptor(30, DescriptorStatus.STOPPING),
            descriptor(40), // killed outright: its file still says READY
        )
        assertEquals(listOf(10L), liveDescriptors(found, isAlive = { it != 40L }).map { it.pid })
    }

    @Test
    fun `liveness reflects real processes`() {
        assertTrue(RunDiscovery.isAlive(ProcessHandle.current().pid()))
        val finished = ProcessBuilder("true").start().apply { waitFor() }
        assertFalse(RunDiscovery.isAlive(finished.pid()))
    }
}
