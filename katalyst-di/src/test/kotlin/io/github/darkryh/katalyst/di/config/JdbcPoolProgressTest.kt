package io.github.darkryh.katalyst.di.config

import io.github.darkryh.katalyst.config.DatabaseConfig
import io.github.darkryh.katalyst.core.annotation.KatalystInternalApi
import io.github.darkryh.katalyst.database.DatabaseFactory
import io.github.darkryh.katalyst.transactions.config.TransactionConfig
import io.github.darkryh.katalyst.transactions.exception.TransactionTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

@OptIn(KatalystInternalApi::class)
class JdbcPoolProgressTest {
    @Test
    fun `a suspended holder of the only connection resumes while checkouts are blocked`() = exercise(1)

    @Test
    fun `a burst after idle can use a new connection while the first is held`() = exercise(2)

    @Test
    fun `cancelled and expired waiters never borrow a connection or block a later root`() = runBlocking {
        val config = DatabaseConfig(
            "jdbc:h2:mem:admission", "org.h2.Driver", "sa", "",
            maxPoolSize = 1, minIdleConnections = 1, jdbcParallelism = 1, connectionTimeout = 4_000,
        )
        DatabaseFactory.create(config).use { factory ->
            val executor = createJdbcExecutor(config)
            val manager = createDatabaseTransactionManager(factory.database, executor)
            val rebound = createDatabaseTransactionManager(factory.database, executor)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val holder = async {
                manager.transaction {
                    entered.complete(Unit)
                    release.await()
                }
            }
            try {
                withTimeout(5_000) {
                    entered.await()
                    val cancelled = async(start = CoroutineStart.UNDISPATCHED) {
                        rebound.transaction { error("cancelled waiter entered") }
                    }
                    assertFailsWith<TransactionTimeoutException> {
                        rebound.transaction(config = TransactionConfig(timeout = 150.milliseconds)) {
                            error("timed out waiter entered")
                        }
                    }
                    cancelled.cancelAndJoin()
                    assertEquals(0, factory.poolSnapshot().pending)
                    assertEquals(1, factory.poolSnapshot().active)
                }
            } finally {
                release.complete(Unit)
                holder.await()
            }
            assertEquals(42, rebound.transaction { manager.transaction { 42 } })
            assertEquals(0L, factory.connectionTimeoutCount())
        }
    }

    @Test
    fun `a request queued behind blocking JDBC cannot start past its timeout`() = runBlocking {
        val config = DatabaseConfig(
            "jdbc:h2:mem:blocked", "org.h2.Driver", "sa", "",
            maxPoolSize = 2, minIdleConnections = 1, jdbcParallelism = 1,
        )
        DatabaseFactory.create(config).use { factory ->
            val manager = createDatabaseTransactionManager(factory.database, createJdbcExecutor(config))
            val entered = CompletableDeferred<Unit>()
            val unblock = CountDownLatch(1)
            val owner = async {
                manager.transaction {
                    entered.complete(Unit)
                    assertTrue(unblock.await(5, TimeUnit.SECONDS))
                }
            }
            entered.await()
            val waiter = async(start = CoroutineStart.UNDISPATCHED) {
                assertFailsWith<TransactionTimeoutException> {
                    manager.transaction(config = TransactionConfig(timeout = 50.milliseconds)) {
                        error("queued transaction started past its deadline")
                    }
                }
            }
            try {
                kotlinx.coroutines.delay(150)
                assertEquals(1, factory.poolSnapshot().active)
            } finally {
                unblock.countDown()
            }
            owner.await()
            waiter.await()
            assertEquals(0, factory.poolSnapshot().active)
        }
    }

    private fun exercise(size: Int) = runBlocking<Unit> {
        val config = DatabaseConfig(
            "jdbc:h2:mem:progress$size", "org.h2.Driver", "sa", "",
            maxPoolSize = size, minIdleConnections = 1, connectionTimeout = 4_000,
        )
        DatabaseFactory.create(config).use { factory ->
            val manager = createDatabaseTransactionManager(factory.database, createJdbcExecutor(config))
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
                val burst = List(32) {
                    async(start = CoroutineStart.UNDISPATCHED) {
                        manager.transaction { sql.queryOne("SELECT 1") { it.getInt(1) } }
                    }
                }
                try {
                    if (size == 1) {
                        // The sole connection is held. No worker should wait inside Hikari.
                        assertEquals(0, factory.poolSnapshot().pending)
                    } else {
                        assertEquals(List(burst.size) { 1 }, burst.awaitAll())
                        assertEquals(2, factory.poolSnapshot().total)
                    }
                } finally {
                    release.complete(Unit)
                }
                assertEquals(1, holder.await())
                assertEquals(List(burst.size) { 1 }, burst.awaitAll())
                assertEquals(0, factory.poolSnapshot().active)
                assertEquals(0, factory.poolSnapshot().pending)
                assertEquals(0L, factory.connectionTimeoutCount(), "Retries must not hide a blocked holder")
            }
        }
    }
}
