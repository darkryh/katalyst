package io.github.darkryh.katalyst.core.lifecycle

/**
 * The framework-owned readiness of the current application. Inject it through the container.
 *
 * [state] tracks the application lifecycle. [check] also evaluates the application's dependencies.
 */
interface ApplicationReadiness {
    /** Current lifecycle state, independent of individual check results. */
    val state: ReadinessState

    /** Evaluates readiness now. Application checks run only while the lifecycle is [ReadinessState.READY]. */
    suspend fun check(): ReadinessReport
}

/** The lifecycle states relevant to accepting traffic. */
enum class ReadinessState {
    /** Bootstrap is still in progress. */
    STARTING,

    /** Bootstrap has completed and application checks can run. */
    READY,

    /** Shutdown has begun. This state is terminal for this application instance. */
    STOPPING,
}

/**
 * Readiness as observed by a single probe.
 *
 * @property state Lifecycle state at the end of the probe.
 * @property failures Failures reported by the checks that ran, in check name order.
 */
data class ReadinessReport(
    val state: ReadinessState,
    val failures: List<ReadinessFailure> = emptyList(),
) {
    /** Whether the lifecycle and every application check allow traffic. */
    val ready: Boolean
        get() = state == ReadinessState.READY && failures.isEmpty()
}

/**
 * A failed application readiness check.
 *
 * @property check Fully qualified JVM class name of the check.
 * @property reason Human-readable explanation suitable for returning from a probe.
 */
data class ReadinessFailure(val check: String, val reason: String)
