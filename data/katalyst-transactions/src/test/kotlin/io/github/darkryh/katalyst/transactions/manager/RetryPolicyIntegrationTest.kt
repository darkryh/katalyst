package io.github.darkryh.katalyst.transactions.manager

import io.github.darkryh.katalyst.events.DomainEvent
import io.github.darkryh.katalyst.testing.database.TestDatabase
import io.github.darkryh.katalyst.testing.database.TestDialect
import io.github.darkryh.katalyst.transactions.adapter.TransactionAdapter
import io.github.darkryh.katalyst.transactions.config.BackoffStrategy
import io.github.darkryh.katalyst.transactions.config.RetryPolicy
import io.github.darkryh.katalyst.transactions.config.TransactionConfig
import io.github.darkryh.katalyst.transactions.context.TransactionEventContext
import io.github.darkryh.katalyst.transactions.hooks.TransactionPhase
import io.github.darkryh.katalyst.transactions.config.TransactionIsolationLevel
import io.github.darkryh.katalyst.transactions.exception.TransactionTimeoutException
import io.github.darkryh.katalyst.transactions.telemetry.TransactionTelemetry
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.DriverManager
import java.sql.SQLException
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds

class RetryPolicyIntegrationTest {
    private fun manager() = DatabaseTransactionManager(
        Database.connect("jdbc:h2:mem:${UUID.randomUUID()};DB_CLOSE_DELAY=-1", driver = "org.h2.Driver"),
    )

    @Test
    fun boundedBackoff() {
        val auto = TransactionConfig().retryPolicy
        assertEquals(5L, auto.forFailure(false).delayMillis(0, 0.5))
        assertEquals(1_000L, auto.forFailure(true).delayMillis(0, 0.5))
        assertEquals(3, auto.forFailure(true).maxRetries)
        assertEquals(500L, auto.windowMillis(false))
        assertEquals(null, auto.windowMillis(true))
        assertEquals(20L, auto.copy(retryWindowMs = 20).windowMillis(true))
        assertEquals(20L, auto.copy(retryWindowMs = 20).windowMillis(false))
        assertEquals(13L, RetryPolicy(initialDelayMs = 13).forFailure(true).delayMillis(0, 0.5))
        assertEquals(0, RetryPolicy.disabled().maxRetries)
        assertEquals(10L, RetryPolicy(initialDelayMs = 10, retryWindowMs = 250).delayMillis(0, 0.5))
        val policy = RetryPolicy.automatic()
        assertEquals(80L, policy.delayMillis(500, 1.0))
        assertEquals(0L, policy.copy(backoffStrategy = BackoffStrategy.IMMEDIATE).delayMillis(31))
        assertEquals(Long.MAX_VALUE, RetryPolicy(initialDelayMs = Long.MAX_VALUE, maxDelayMs = Long.MAX_VALUE,
            backoffStrategy = BackoffStrategy.LINEAR, jitterFactor = 0.0).delayMillis(5))
        assertFailsWith<IllegalArgumentException> { policy.copy(maxRetries = Int.MAX_VALUE) }
        assertFailsWith<IllegalArgumentException> { policy.copy(maxRetries = -1) }
        assertFailsWith<IllegalArgumentException> { policy.copy(retryWindowMs = 0) }
        assertFailsWith<IllegalArgumentException> { policy.copy(initialDelayMs = -1) }
        assertFailsWith<IllegalArgumentException> { policy.copy(jitterFactor = Double.NaN) }
        assertFailsWith<IllegalArgumentException> { TransactionConfig(serializationKey = " ") }
    }

    @Test
    fun windowAndDisabledPreserveTheFailure() = runBlocking {
        val manager = manager()
        for (policy in listOf(RetryPolicy.disabled(), RetryPolicy(retryWindowMs = 100))) {
            var calls = 0
            val failure = SQLException("abort", "40001")
            val thrown = assertFailsWith<SQLException> {
                manager.transaction(config = TransactionConfig(retryPolicy = policy)) {
                    calls++
                    throw failure
                }
            }
            assertSame(failure, thrown)
            assertEquals(1, calls)
        }
    }

    @Test
    fun cancelledWaiterDoesNotLeakOrBlockAnotherKey() = runBlocking {
        val keys = TransactionKeys()
        val release = CompletableDeferred<Unit>()
        val owner = launch(start = CoroutineStart.UNDISPATCHED) { keys.run("a") { release.await() } }
        val waiter = launch(start = CoroutineStart.UNDISPATCHED) { keys.run("a") { error("cancelled") } }
        waiter.cancelAndJoin()
        assertEquals(1, keys.size)
        withTimeout(5.seconds) { keys.run("b") { assertEquals(2, keys.size) } }
        release.complete(Unit)
        owner.join()
        assertEquals(0, keys.size)
    }

    private data class Changed(val attempt: Int) : DomainEvent

    @Test
    fun replayDiscardsFailedWritesAndEventsAndReleasesKeyBeforePostCommit() = runBlocking {
        val manager = manager()
        val config = TransactionConfig(serializationKey = "record", retryPolicy = RetryPolicy(initialDelayMs = 10, retryWindowMs = 250).copy(retryWindowMs = null))
        manager.transaction { (this as JdbcTransaction).exec("CREATE TABLE retry_log (id INT PRIMARY KEY)") }
        val delivered = mutableListOf<Int>()
        manager.addAdapter(object : TransactionAdapter {
            override fun name() = "test delivery"
            override suspend fun onPhase(phase: TransactionPhase, context: TransactionEventContext) {
                if (phase == TransactionPhase.AFTER_COMMIT && context.hasPendingEvents()) {
                    delivered += context.getPendingEvents().map { (it as Changed).attempt }
                    manager.transaction(config = config) { (this as JdbcTransaction).exec("SELECT 1") }
                }
            }
        })
        var attempts = 0
        withTimeout(10.seconds) {
            manager.transaction(config = config) {
                attempts++
                val outer = this
                manager.transaction(config = config) { assertSame(outer, this) }
                assertFailsWith<IllegalArgumentException> {
                    manager.transaction(config = config.copy(serializationKey = "other")) { error("wrong key") }
                }
                (this as JdbcTransaction).exec("INSERT INTO retry_log VALUES ($attempts)")
                currentCoroutineContext()[TransactionEventContext]!!.queueEvent(Changed(attempts))
                if (attempts == 1) throw SQLException("serialization failure", "40001")
            }
        }
        assertEquals(listOf(2), delivered)
        val rows = manager.transaction {
            (this as JdbcTransaction).exec("SELECT id FROM retry_log") { rs -> buildList { while (rs.next()) add(rs.getInt(1)) } }
        }
        assertEquals(listOf(2), rows)
    }

    @Test
    fun concurrentFirstInsertAndReadModifyWritePreserveEveryIncrement() = runBlocking {
        for (dialect in TestDialect.entries) {
            TestDatabase.open(dialect).use { db ->
                val manager = DatabaseTransactionManager(Database.connect(db.url, driver = dialect.driver, user = db.user, password = db.password))
                manager.transaction { (this as JdbcTransaction).exec("CREATE TABLE hot (id INT PRIMARY KEY, total INT NOT NULL)") }
                val config = TransactionConfig(serializationKey = "hot:1", retryPolicy = RetryPolicy.disabled())
                withTimeout(30.seconds) {
                    List(32) {
                        async {
                            manager.transaction(config = config) {
                                val tx = this as JdbcTransaction
                                val old = tx.exec("SELECT total FROM hot WHERE id=1") { if (it.next()) it.getInt(1) else null }
                                if (old == null) tx.exec("INSERT INTO hot VALUES (1, 1)")
                                else tx.exec("UPDATE hot SET total=${old + 1} WHERE id=1")
                            }
                        }
                    }.awaitAll()
                }
                val total = manager.transaction {
                    (this as JdbcTransaction).exec("SELECT total FROM hot WHERE id=1") { it.next(); it.getInt(1) }
                }
                assertEquals(32, total, dialect.name)
            }
        }
    }

    @Test
    fun queuedAttemptTimesOutWithoutExecutingItsBlock() = runBlocking {
        val manager = manager()
        val config = TransactionConfig(serializationKey = "account", retryPolicy = RetryPolicy.disabled())
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        withTimeout(10.seconds) {
            val owner = launch {
                manager.transaction(config = config) {
                    entered.complete(Unit)
                    release.await()
                }
            }
            entered.await()
            try {
                assertFailsWith<TransactionTimeoutException> {
                    manager.transaction(config = config.copy(timeout = 100.milliseconds)) { error("entered") }
                }
            } finally {
                release.complete(Unit)
                owner.join()
            }
            assertEquals(42, manager.transaction(config = config) { 42 })
        }
    }

    @Test
    fun competingPostgresConnectionForcesFreshSnapshotAndSingleDelivery() = runBlocking {
        TestDatabase.open(TestDialect.POSTGRES).use { db ->
            val manager = DatabaseTransactionManager(
                Database.connect(db.url, driver = db.dialect.driver, user = db.user, password = db.password),
            )
            manager.transaction {
                (this as JdbcTransaction).exec("CREATE TABLE balance (id INT PRIMARY KEY, total INT NOT NULL)")
                exec("INSERT INTO balance VALUES (1, 0)")
            }
            val observed = mutableListOf<Int>()
            val delivered = mutableListOf<Int>()
            manager.addAdapter(object : TransactionAdapter {
                override fun name() = "balance"
                override suspend fun onPhase(phase: TransactionPhase, context: TransactionEventContext) {
                    if (phase == TransactionPhase.AFTER_COMMIT) {
                        delivered += context.getPendingEvents().map { (it as Changed).attempt }
                    }
                }
            })
            val retries = TransactionTelemetry.retries
            val config = TransactionConfig(
                isolationLevel = TransactionIsolationLevel.REPEATABLE_READ,
            )
            manager.transaction(config = config) {
                val tx = this as JdbcTransaction
                val total = tx.exec("SELECT total FROM balance WHERE id=1") { it.next(); it.getInt(1) }!!
                observed += total
                currentCoroutineContext()[TransactionEventContext]!!.queueEvent(Changed(total + 1))
                if (observed.size == 1) {
                    DriverManager.getConnection(db.url, db.user, db.password).use { connection ->
                        connection.createStatement().use { it.executeUpdate("UPDATE balance SET total=10 WHERE id=1") }
                    }
                }
                tx.exec("UPDATE balance SET total=${total + 1} WHERE id=1")
            }
            assertEquals(listOf(0, 10), observed)
            assertEquals(listOf(11), delivered)
            assertEquals(retries + 1, TransactionTelemetry.retries)
            val stored = manager.transaction {
                (this as JdbcTransaction).exec("SELECT total FROM balance") { it.next(); it.getInt(1) }
            }
            assertEquals(11, stored)
        }
    }
}
