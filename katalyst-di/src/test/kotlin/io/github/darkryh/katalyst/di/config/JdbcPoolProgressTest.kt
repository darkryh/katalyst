package io.github.darkryh.katalyst.di.config

import io.github.darkryh.katalyst.config.DatabaseConfig
import io.github.darkryh.katalyst.core.annotation.KatalystInternalApi
import io.github.darkryh.katalyst.database.DatabaseFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(KatalystInternalApi::class)
class JdbcPoolProgressTest {
    @Test
    fun `a suspended holder of the only connection resumes while checkouts are blocked`() = exercise(1)

    @Test
    fun `a burst after idle can use a new connection while the first is held`() = exercise(2)

    private fun exercise(size: Int) = runBlocking<Unit> {
        val config = DatabaseConfig(
            "jdbc:h2:mem:progress$size", "org.h2.Driver", "sa", "",
            maxPoolSize = size, minIdleConnections = 1, connectionTimeout = 4_000,
        )
        DatabaseFactory.create(config).use { factory ->
            val manager = createDatabaseTransactionManager(factory.database, createJdbcDispatcher(config))
            val sql = factory.createSqlExecutor()
            withTimeout(10_000) {
                val acquired = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                assertEquals(1, factory.poolSnapshot().idle)
                val holder = async {
                    manager.transaction {
                        acquired.complete(Unit)
                        release.await()
                        sql.queryOne("SELECT 1") { it.getInt(1) }
                    }
                }
                acquired.await()
                val burst = List(4) {
                    async { manager.transaction { sql.queryOne("SELECT 1") { it.getInt(1) } } }
                }
                try {
                    if (size == 1) {
                        while (factory.poolSnapshot().pending < burst.size) delay(5)
                    } else {
                        assertEquals(List(4) { 1 }, burst.awaitAll())
                        assertEquals(2, factory.poolSnapshot().total)
                    }
                } finally {
                    release.complete(Unit)
                }
                assertEquals(1, holder.await())
                assertEquals(List(4) { 1 }, burst.awaitAll())
                assertEquals(0, factory.poolSnapshot().active)
                assertEquals(0, factory.poolSnapshot().pending)
                assertEquals(0L, factory.connectionTimeoutCount(), "Retries must not hide a blocked holder")
            }
        }
    }
}
