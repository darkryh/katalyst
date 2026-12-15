package io.github.darkryh.katalyst.transactions.manager

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Semaphore

/**
 * Execution resources shared by managers using the same JDBC pool.
 *
 * [dispatcher] bounds runnable work. [maxConnections] bounds attempts that can own
 * a connection, including attempts suspended inside a transaction. Waiting for a
 * permit suspends the caller without blocking a worker in the connection pool.
 */
class JdbcTransactionExecutor(
    internal val dispatcher: CoroutineDispatcher,
    maxConnections: Int,
) {
    internal val permits = Semaphore(maxConnections)
}
