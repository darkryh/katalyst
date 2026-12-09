package io.github.darkryh.katalyst.di.lifecycle

/**
 * Structured startup report assembled from lifecycle trackers.
 */
data class StartupLifecycleReport(
    val totalBootstrapTimeMs: Long,
    val lifecycles: List<LifecycleReport>,
    val warningCounts: WarningCounts
) {
    data class LifecycleReport(
        val lifecycleRef: String,
        val name: String,
        val status: String,
        val durationMs: Long,
        val message: String?
    )

    data class WarningCounts(
        val critical: Int,
        val warning: Int,
        val info: Int
    )
}

/**
 * Facade for reading startup lifecycle state in a stable format.
 */
object LifecycleStatusReport {
    /** A recorded startup warning, including its optional remediation hint. */
    data class Warning(val category: String, val message: String, val severity: String, val hint: String?)

    /** Phase timestamps keyed by lifecycle reference. Pending phases have no timestamps. */
    data class PhaseTiming(val startedAtEpochMs: Long?, val endedAtEpochMs: Long?)

    /** Detailed observations recorded by the current boot. */
    data class Details(
        val phases: Map<String, PhaseTiming>,
        val warnings: List<Warning>,
        val actualWallClockMs: Long?,
    )

    @Volatile private var wallClockMs: Long? = null

    /** Returns the startup warning ledger, phase timestamps and elapsed app startup time. */
    fun details(): Details = Details(
        BootstrapProgress.getLifecycles().associate {
            it.lifecycle.lifecycleRef to PhaseTiming(it.startTime.takeIf { ms -> ms > 0 }, it.endTime.takeIf { ms -> ms > 0 })
        },
        StartupWarnings.get().map { Warning(it.category, it.message, it.severity.name, it.hint) },
        wallClockMs,
    )

    internal fun recordWallClock(milliseconds: Long?) {
        wallClockMs = milliseconds
    }

    fun snapshot(): StartupLifecycleReport {
        val lifecycles = BootstrapProgress.getLifecycles().map { lifecycle ->
            StartupLifecycleReport.LifecycleReport(
                lifecycleRef = lifecycle.lifecycle.lifecycleRef,
                name = lifecycle.lifecycle.displayName,
                status = lifecycle.status.name,
                durationMs = if (lifecycle.endTime > 0 && lifecycle.startTime > 0) {
                    lifecycle.endTime - lifecycle.startTime
                } else {
                    0L
                },
                message = lifecycle.message
            )
        }
        return StartupLifecycleReport(
            totalBootstrapTimeMs = BootstrapProgress.getTotalBootstrapTime(),
            lifecycles = lifecycles,
            warningCounts = StartupLifecycleReport.WarningCounts(
                critical = StartupWarnings.countCritical(),
                warning = StartupWarnings.countWarning(),
                info = StartupWarnings.countInfo()
            )
        )
    }
}
