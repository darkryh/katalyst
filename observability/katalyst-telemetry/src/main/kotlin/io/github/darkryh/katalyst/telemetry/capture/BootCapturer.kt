package io.github.darkryh.katalyst.telemetry.capture

import io.github.darkryh.katalyst.di.lifecycle.LifecycleStatusReport
import io.github.darkryh.katalyst.di.lifecycle.StartupLifecycleReport
import io.github.darkryh.katalyst.telemetry.model.BootPhase
import io.github.darkryh.katalyst.telemetry.model.BootTimeline
import io.github.darkryh.katalyst.telemetry.model.PhaseStatus
import io.github.darkryh.katalyst.telemetry.model.StartupWarning
import io.github.darkryh.katalyst.telemetry.model.Severity
import io.github.darkryh.katalyst.telemetry.store.TelemetryStore

class BootCapturer : SubsystemCapturer {

    override val id: String = "boot"

    override fun install(store: TelemetryStore) {
        store.bootProvider = { readTimeline() }
    }

    private fun readTimeline(): BootTimeline = timeline(
        LifecycleStatusReport.snapshot(), LifecycleStatusReport.details(), System.currentTimeMillis(),
    )

    internal fun timeline(
        report: StartupLifecycleReport,
        details: LifecycleStatusReport.Details,
        nowMs: Long,
    ): BootTimeline {
        val phases = report.lifecycles.map { lifecycle ->
            val timing = details.phases[lifecycle.lifecycleRef]
            BootPhase(
                ref = lifecycle.lifecycleRef,
                name = lifecycle.name,
                status = toPhaseStatus(lifecycle.status),
                startedAtEpochMs = timing?.startedAtEpochMs,
                endedAtEpochMs = timing?.endedAtEpochMs,
                durationMs = lifecycle.durationMs.takeIf { timing?.endedAtEpochMs != null },
                message = lifecycle.message,
            )
        }
        val running = phases.firstOrNull { it.status == PhaseStatus.RUNNING }
        return BootTimeline(
            phases = phases,
            runningPhaseRef = running?.ref,
            elapsedInPhaseMs = running?.startedAtEpochMs?.let { (nowMs - it).coerceAtLeast(0) },
            actualWallClockMs = details.actualWallClockMs,
            warnings = details.warnings.take(128).map {
                StartupWarning(it.category, it.message, Severity.valueOf(it.severity), it.hint)
            },
            totalBootstrapTimeMs = report.totalBootstrapTimeMs.takeIf { it > 0L },
            criticalCount = report.warningCounts.critical,
            warningCount = report.warningCounts.warning,
            infoCount = report.warningCounts.info,
        )
    }

    /**
     * The framework exposes phase state as the `.name` of its own `PhaseStatus` enum, whose constants
     * mirror the telemetry model one-for-one. Match by name and fall back to [PhaseStatus.PENDING]
     * so an unexpected value can never throw out of the provider.
     */
    private fun toPhaseStatus(raw: String): PhaseStatus =
        PhaseStatus.entries.firstOrNull { it.name == raw } ?: PhaseStatus.PENDING
}
