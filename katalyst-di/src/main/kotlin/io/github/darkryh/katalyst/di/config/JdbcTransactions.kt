package io.github.darkryh.katalyst.di.config

import io.github.darkryh.katalyst.config.DatabaseConfig
import io.github.darkryh.katalyst.transactions.config.TransactionConfig
import io.github.darkryh.katalyst.transactions.manager.DatabaseTransactionManager
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import org.jetbrains.exposed.v1.jdbc.Database
import org.slf4j.LoggerFactory

internal fun createJdbcDispatcher(config: DatabaseConfig): CoroutineDispatcher {
    val recommended = config.maxPoolSize * 2L
    val explicit = config.jdbcParallelism
    if (explicit != null && explicit < recommended) {
        LoggerFactory.getLogger(DatabaseTransactionManager::class.java).warn(
            "Configured jdbcParallelism ({}) is below twice maxPoolSize ({}). " +
                "Blocked connection checkouts can delay transactions that are holding connections.",
            explicit, recommended,
        )
    }
    val parallelism = explicit ?: recommended.coerceIn(64, Int.MAX_VALUE.toLong()).toInt()
    return Dispatchers.IO.limitedParallelism(parallelism)
}

internal fun createDatabaseTransactionManager(
    database: Database,
    jdbcDispatcher: CoroutineDispatcher,
    phaseLoggingEnabled: Boolean = true,
): DatabaseTransactionManager = DatabaseTransactionManager(
    database = database,
    defaultTransactionConfig = TransactionConfig(phaseLoggingEnabled = phaseLoggingEnabled),
    jdbcDispatcher = jdbcDispatcher,
)
