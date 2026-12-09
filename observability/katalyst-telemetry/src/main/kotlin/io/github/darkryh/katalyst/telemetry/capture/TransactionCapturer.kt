package io.github.darkryh.katalyst.telemetry.capture

import io.github.darkryh.katalyst.core.di.KatalystContainerProvider
import io.github.darkryh.katalyst.core.di.getOrNull
import io.github.darkryh.katalyst.telemetry.model.AdapterEntry
import io.github.darkryh.katalyst.telemetry.model.TransactionSnapshot
import io.github.darkryh.katalyst.telemetry.store.TelemetryStore
import io.github.darkryh.katalyst.transactions.manager.DatabaseTransactionManager
import io.github.darkryh.katalyst.transactions.telemetry.TransactionTelemetry

class TransactionCapturer : SubsystemCapturer {

    override val id: String = "transactions"

    override fun install(store: TelemetryStore) {
        store.transactionProvider = provider@{
            val container = KatalystContainerProvider.currentOrNull() ?: return@provider null

            // Gate on the subsystem actually being wired; absent manager => nothing to report.
            val manager = runCatching { container.getOrNull<DatabaseTransactionManager>() }.getOrNull()
                ?: return@provider null

            val adapters = manager.adapterInventory().take(64).map {
                AdapterEntry(it.name, it.priority, it.critical)
            }
            val defaults = manager.defaultConfiguration()

            val (p50, p95, p99) = TransactionTelemetry.percentiles()
            val rolledBack = TransactionTelemetry.rolledBack
            val timedOut = TransactionTelemetry.timedOut

            TransactionSnapshot(
                adapters = adapters,
                metricsCollectorAttached = true,
                isolationConfigured = defaults.isolationLevel.name,
                isolationEffective = if (defaults.isolationLevel.name != "READ_COMMITTED") defaults.isolationLevel.name
                    else container.getOrNull<io.github.darkryh.katalyst.config.DatabaseConfig>()
                        ?.transactionIsolation?.removePrefix("TRANSACTION_"),
                timeoutMs = defaults.timeout.inWholeMilliseconds,
                maxRetries = defaults.retryPolicy.maxRetries,
                committed = TransactionTelemetry.committed,
                rolledBack = rolledBack,
                timedOut = timedOut,
                failed = rolledBack + timedOut,
                p50Ms = p50,
                p95Ms = p95,
                p99Ms = p99,
                inFlight = manager.activeTransactions().map {
                    io.github.darkryh.katalyst.telemetry.model.InFlightTransaction(
                        it.transactionId, it.workflowId, it.state, it.depth, it.ageMs, it.pendingEvents, it.deferredSideEffects,
                    )
                },
            )
        }
    }
}
