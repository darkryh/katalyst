package io.github.darkryh.katalyst.di.module

import io.github.darkryh.katalyst.config.DatabaseConfig
import io.github.darkryh.katalyst.database.DatabaseFactory
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException

/**
 * A connection pool being opened on its own thread while the bootstrap continues with work that does not need it.
 *
 * The pool is handed over exactly once, by [await], at the point where the container resolves the database factory:
 * a failure to open it surfaces there, to the same caller and with the same exception, as when the pool was opened
 * inline. A pool nobody asked for before the bootstrap ended is closed by [discard], and never blocks the caller
 * even when the database is unreachable.
 */
internal class PendingDatabaseFactory(
    config: DatabaseConfig,
    open: (DatabaseConfig) -> DatabaseFactory = DatabaseFactory::create,
) {
    private val result = CompletableFuture<DatabaseFactory>()
    private var handedOver = false
    private var discarded = false

    init {
        Thread({
            try {
                val factory = open(config)
                val abandoned = synchronized(this) { discarded.also { if (!it) result.complete(factory) } }
                if (abandoned) runCatching { factory.close() }
            } catch (failure: Throwable) {
                result.completeExceptionally(failure)
            }
        }, "katalyst-database-pool").apply { isDaemon = true }.start()
    }

    /** Waits for the pool and hands it over. Rethrows the failure that stopped it from opening. */
    fun await(): DatabaseFactory {
        synchronized(this) {
            check(!discarded) { "the database pool was discarded" }
            handedOver = true
        }
        try {
            return result.get()
        } catch (failure: ExecutionException) {
            throw failure.cause ?: failure
        }
    }

    /** Closes the pool, now or as soon as it finishes opening, unless it was already handed over. Idempotent. */
    fun discard() {
        val ready = synchronized(this) {
            if (handedOver || discarded) return
            discarded = true
            result.takeIf { it.isDone && !it.isCompletedExceptionally }?.get()
        }
        ready?.let { runCatching { it.close() } }
    }
}
