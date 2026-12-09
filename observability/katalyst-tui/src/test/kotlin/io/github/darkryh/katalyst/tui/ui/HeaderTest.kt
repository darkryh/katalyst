package io.github.darkryh.katalyst.tui.ui

import io.github.darkryh.katalyst.telemetry.model.HealthLevel
import io.github.darkryh.katalyst.tui.viewmodel.AttachStatus
import io.github.darkryh.katalyst.tui.viewmodel.InspectorUiState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The header the user sees on every screen: who is attached, where it serves, and how it is. */
class HeaderTest {
    private fun health(transform: (io.github.darkryh.katalyst.telemetry.model.HealthSummary) -> io.github.darkryh.katalyst.telemetry.model.HealthSummary) =
        attachedState(sampleSnapshot.copy(health = transform(sampleSnapshot.health)))

    @Test
    fun `a healthy backend reads as four capitalised, coloured chips`() {
        assertEquals(
            listOf(
                StatusChip("Container ready", Tone.OK),
                StatusChip("DI Koin"),
                StatusChip("Boot complete", Tone.OK),
                StatusChip("Health OK", Tone.OK),
                StatusChip("http://localhost:8201"),
            ),
            headerChips(attachedState()),
        )
    }

    @Test
    fun `trouble turns the chips amber and red`() {
        val chips = headerChips(health { it.copy(level = HealthLevel.DEGRADED, warningCount = 2, criticalCount = 1) })
        assertEquals(StatusChip("Health degraded", Tone.WARN), chips[3])
        assertEquals(StatusChip("1 critical issue", Tone.BAD), chips[4])
        assertEquals(StatusChip("2 warnings", Tone.WARN), chips[5])

        assertEquals(StatusChip("Health error", Tone.BAD), headerChips(health { it.copy(level = HealthLevel.ERROR) })[3])
        assertEquals(StatusChip("Container not ready", Tone.BAD), headerChips(health { it.copy(containerReady = false) })[0])
    }

    @Test
    fun `boot progress and failure are spelled out`() {
        assertEquals(StatusChip("Booting…", Tone.INFO), headerChips(health { it.copy(bootComplete = false) })[2])
        assertEquals(
            StatusChip("Boot failed: HTTP Server Startup", Tone.BAD),
            headerChips(health { it.copy(bootComplete = false, bootFailedPhase = "HTTP Server Startup") })[2],
        )
    }

    @Test
    fun `before the first snapshot the strip says it is waiting`() {
        assertEquals(listOf(StatusChip("Waiting for the first snapshot…")), headerChips(InspectorUiState()))
    }

    @Test
    fun `the attach line names the application, not its main class`() {
        assertEquals(AttachLine("Attached  katalyst-example  pid 4242", Tone.OK), attachLine(attachedState()))

        val legacy = sampleSnapshot.copy(meta = sampleSnapshot.meta.copy(appName = "ApplicationKt"))
        assertEquals("Attached  Application  pid 4242", attachLine(attachedState(legacy)).text)
        assertEquals("katalyst-example", displayAppName("katalyst-example"))
        assertEquals("OrderService", displayAppName("OrderServiceKt"))
        assertEquals("Kt", displayAppName("Kt"))
    }

    @Test
    fun `discovering and detached are amber and red`() {
        assertEquals(Tone.WARN, attachLine(InspectorUiState(attach = AttachStatus.Discovering)).tone)
        val detached = attachLine(InspectorUiState(attach = AttachStatus.Detached, lastError = "no response from backend"))
        assertEquals(AttachLine("No response from backend", Tone.BAD), detached)
    }

    @Test
    fun `the server url is what a user would type, never the telemetry port`() {
        assertEquals("http://localhost:8201", serverUrl(attachedState()))
        val bound = sampleSnapshot.copy(http = sampleSnapshot.http!!.copy(host = "10.0.0.5", port = 9090))
        assertEquals("http://10.0.0.5:9090", serverUrl(attachedState(bound)))
        assertNull(serverUrl(attachedState(sampleSnapshot.copy(http = null))))
        assertNull(serverUrl(InspectorUiState()))
    }
}
