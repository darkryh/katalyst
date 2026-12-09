package io.github.darkryh.katalyst.telemetry.capture

import io.github.darkryh.katalyst.di.error.CircularDependencyError
import io.github.darkryh.katalyst.di.lifecycle.LifecycleStatusReport
import io.github.darkryh.katalyst.di.lifecycle.StartupLifecycleReport
import io.github.darkryh.katalyst.telemetry.model.PhaseStatus
import io.github.darkryh.katalyst.telemetry.model.Severity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class BootAndWiringCapturerTest {
    @Test
    fun `phase timestamps elapsed duration and detailed warnings are preserved`() {
        val report = StartupLifecycleReport(
            totalBootstrapTimeMs = 20,
            lifecycles = listOf(
                StartupLifecycleReport.LifecycleReport("boot", "Boot", "COMPLETED", 20, "Container ready"),
                StartupLifecycleReport.LifecycleReport("ready", "Ready", "RUNNING", 0, null),
            ),
            warningCounts = StartupLifecycleReport.WarningCounts(0, 1, 0),
        )
        val details = LifecycleStatusReport.Details(
            phases = mapOf(
                "boot" to LifecycleStatusReport.PhaseTiming(100, 120),
                "ready" to LifecycleStatusReport.PhaseTiming(130, null),
            ),
            warnings = listOf(LifecycleStatusReport.Warning("Database", "Schema needs attention", "WARNING", "Run migrations")),
            actualWallClockMs = null,
        )
        val timeline = BootCapturer().timeline(report, details, nowMs = 150)
        assertEquals("ready", timeline.runningPhaseRef)
        assertEquals(20L, timeline.elapsedInPhaseMs)
        assertEquals(20L, timeline.totalBootstrapTimeMs)
        assertNull(timeline.actualWallClockMs)
        assertEquals(100L, timeline.phases.first().startedAtEpochMs)
        assertEquals(120L, timeline.phases.first().endedAtEpochMs)
        assertEquals(20L, timeline.phases.first().durationMs)
        assertEquals(PhaseStatus.COMPLETED, timeline.phases.first().status)
        assertEquals("Container ready", timeline.phases.first().message)
        assertNull(timeline.phases.last().endedAtEpochMs)
        assertEquals(1, timeline.warningCount)
        val warning = timeline.warnings.single()
        assertEquals("Database", warning.category)
        assertEquals("Schema needs attention", warning.message)
        assertEquals(Severity.WARNING, warning.severity)
        assertEquals("Run migrations", warning.hint)
    }

    @Test
    fun `a validator cycle is surfaced as named wiring entries`() {
        val error = WiringCapturer().validationEntry(CircularDependencyError(listOf(String::class, Any::class, String::class)))
        assertEquals("CircularDependencyError", error.kind)
        assertEquals(String::class.java.name, error.component)
        assertNull(error.requiredType)
        assertEquals(listOf(String::class.java.name, Any::class.java.name, String::class.java.name), error.cyclePath)
    }
}
