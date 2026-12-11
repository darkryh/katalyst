package io.github.darkryh.katalyst.core.lifecycle

/**
 * A traffic prerequisite discovered under the application's scan packages and constructor-injected.
 *
 * Probes may invoke the same singleton concurrently. Keep checks lightweight and cancellation-cooperative.
 */
fun interface ReadinessCheck {
    /** Evaluates this prerequisite for the current probe. */
    suspend fun check(): ReadinessResult
}

/** The outcome of one [ReadinessCheck]. */
sealed interface ReadinessResult {
    /** The prerequisite is satisfied. */
    data object Ready : ReadinessResult

    /**
     * The prerequisite is unavailable.
     *
     * @property reason Human-readable explanation safe to expose to probe callers.
     */
    data class NotReady(val reason: String) : ReadinessResult
}
