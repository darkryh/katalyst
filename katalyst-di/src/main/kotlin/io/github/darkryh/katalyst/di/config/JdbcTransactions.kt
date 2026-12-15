package io.github.darkryh.katalyst.di.config

import io.github.darkryh.katalyst.transactions.config.RetryPolicy
import io.github.darkryh.katalyst.config.DatabaseConfig
import io.github.darkryh.katalyst.transactions.config.TransactionConfig
import io.github.darkryh.katalyst.transactions.manager.DatabaseTransactionManager
import io.github.darkryh.katalyst.transactions.manager.JdbcTransactionExecutor
import kotlinx.coroutines.Dispatchers
import org.jetbrains.exposed.v1.jdbc.Database

internal fun jdbcWorkerCount(config: DatabaseConfig, processors: Int): Int {
    config.jdbcParallelism?.let { return it }
    // One extra worker overlaps a blocking driver call with runnable work. A
    // separate pool permit keeps suspended connection owners within capacity.
    return minOf(processors.toLong() + 1, config.maxPoolSize.toLong()).coerceAtLeast(2).toInt()
}

internal fun createJdbcExecutor(config: DatabaseConfig): JdbcTransactionExecutor {
    val workers = jdbcWorkerCount(config, Runtime.getRuntime().availableProcessors())
    return JdbcTransactionExecutor(Dispatchers.IO.limitedParallelism(workers), config.maxPoolSize)
}

internal fun createDatabaseTransactionManager(
    database: Database,
    jdbcExecutor: JdbcTransactionExecutor,
    phaseLoggingEnabled: Boolean = true,
    retryPolicy: RetryPolicy = RetryPolicy.automatic(),
): DatabaseTransactionManager = DatabaseTransactionManager(
    database = database,
    defaultTransactionConfig = TransactionConfig(phaseLoggingEnabled = phaseLoggingEnabled, retryPolicy = retryPolicy),
    jdbcExecutor = jdbcExecutor,
)
