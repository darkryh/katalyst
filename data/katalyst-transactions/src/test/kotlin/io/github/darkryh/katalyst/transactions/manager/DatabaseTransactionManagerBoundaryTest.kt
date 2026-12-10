package io.github.darkryh.katalyst.transactions.manager

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.github.darkryh.katalyst.transactions.adapter.TransactionAdapter
import io.github.darkryh.katalyst.transactions.config.BackoffStrategy
import io.github.darkryh.katalyst.transactions.config.RetryPolicy
import io.github.darkryh.katalyst.transactions.config.TransactionConfig
import io.github.darkryh.katalyst.transactions.context.TransactionEventContext
import io.github.darkryh.katalyst.transactions.exception.TransactionTimeoutException
import io.github.darkryh.katalyst.transactions.hooks.TransactionPhase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.statements.StatementInterceptor
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.slf4j.LoggerFactory
import java.sql.SQLException
import java.sql.SQLTransientConnectionException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

class DatabaseTransactionManagerBoundaryTest {
    private val immediate = RetryPolicy(maxRetries = 1, backoffStrategy = BackoffStrategy.IMMEDIATE)
    private val explicit = immediate.copy(retryableExceptions = setOf(Exception::class))

    @Test
    fun `transient checkout failures retry before user work`() = runBlocking {
        pool().use { pool ->
            val failures = AtomicInteger()
            var failure: SQLException = SQLTransientConnectionException("pool unavailable")
            val database = Database.connect(getNewConnection = {
                if (failures.getAndUpdate { (it - 1).coerceAtLeast(0) } > 0) throw failure
                pool.connection
            })
            val manager = DatabaseTransactionManager(database)
            manager.transaction { (this as JdbcTransaction).exec("SELECT 1") }
            for (checkoutFailure in listOf(failure, SQLException("checkout failed", "08001"), SQLException("checkout failed", "08004"))) {
                failure = checkoutFailure
                failures.set(1)
                var bodies = 0
                manager.transaction(config = TransactionConfig(retryPolicy = immediate)) {
                    bodies++
                    (this as JdbcTransaction).exec("SELECT 1")
                }
                assertEquals(1, bodies)
                assertEquals(0, failures.get())
            }
        }
    }

    @Test
    fun `body failures cannot qualify as connection acquisition failures`() = runBlocking {
        pool().use { pool ->
            val manager = DatabaseTransactionManager(Database.connect(pool))
            for ((failure, policy) in listOf(
                SQLException("plain SQL failure") to immediate,
                SQLTransientConnectionException("connection lost", "08001") to immediate,
                RuntimeException(SQLException("duplicate", "23505")) to explicit,
                CancellationException("cancelled") to explicit,
            )) {
                var bodies = 0
                val thrown = assertFailsWith<Exception> {
                    manager.transaction(config = TransactionConfig(retryPolicy = policy)) {
                        bodies++
                        throw failure
                    }
                }
                assertEquals(failure::class, thrown::class)
                assertEquals(failure.message, thrown.message)
                assertEquals(1, bodies)
            }
        }
    }

    @Test
    fun `an integrity violation matched by retryable classes warns once per manager`() = runBlocking {
        val logger = LoggerFactory.getLogger(DatabaseTransactionManager::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            pool().use { pool ->
                val manager = DatabaseTransactionManager(Database.connect(pool))
                val config = TransactionConfig(retryPolicy = explicit)
                repeat(2) {
                    assertFailsWith<SQLException> {
                        manager.transaction(config = config) { throw SQLException("duplicate", "23505") }
                    }
                }
                val warnings = appender.list.filter {
                    it.level == Level.WARN && it.formattedMessage.contains("RetryPolicy.retryIf")
                }
                assertEquals(1, warnings.size)
            }
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
    }

    @Test
    fun `blocking JDBC work can finish under a virtual time caller`() = runTest {
        pool().use { pool ->
            val manager = DatabaseTransactionManager(Database.connect(pool))
            val result = manager.transaction {
                Thread.sleep(50)
                "ok"
            }
            assertEquals("ok", result)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `blocking JDBC work uses the real deadline under a virtual time caller`() = runTest {
        pool().use { pool ->
            val manager = DatabaseTransactionManager(Database.connect(pool))
            val timeout = 200.milliseconds
            val start = TimeSource.Monotonic.markNow()
            val failure = assertFailsWith<TransactionTimeoutException> {
                manager.transaction(config = TransactionConfig(timeout = timeout)) {
                    Thread.sleep(1_000)
                    "too late"
                }
            }
            val elapsed = start.elapsedNow()
            assertEquals(timeout, failure.timeout)
            assertEquals(0L, testScheduler.currentTime)
            assertTrue(elapsed in timeout..5.seconds, "Transaction timed out after $elapsed of wall time")
        }
    }

    @Test
    fun `slow after commit hook outlives transaction deadline`() = runTest {
        pool().use { pool ->
            val manager = DatabaseTransactionManager(Database.connect(pool), jdbcDispatcher = StandardTestDispatcher(testScheduler))
            var bodies = 0
            var hooks = 0
            manager.afterCommit {
                delay(100)
                hooks++
            }
            val result = manager.transaction(config = TransactionConfig(timeout = 10.milliseconds, retryPolicy = explicit)) {
                bodies++
                "committed"
            }
            assertEquals("committed", result)
            assertEquals(1, bodies)
            assertEquals(1, hooks)
        }
    }

    @Test
    fun `after commit adapter failure does not replay the body`() = runBlocking {
        pool().use { pool ->
            val manager = DatabaseTransactionManager(Database.connect(pool))
            var hooks = 0
            var bodies = 0
            manager.afterCommit {
                hooks++
                throw SQLException("adapter failed", "40001")
            }
            manager.transaction(config = TransactionConfig(retryPolicy = explicit)) { bodies++ }
            assertEquals(1, bodies)
            assertEquals(1, hooks)
        }
    }

    @Test
    fun `commit interceptor failures cannot replay an uncertain or confirmed commit`() = runBlocking {
        pool().use { pool ->
            val manager = DatabaseTransactionManager(Database.connect(pool))
            for (afterCommit in listOf(false, true)) {
                var bodies = 0
                assertFailsWith<SQLException> {
                    manager.transaction(config = TransactionConfig(retryPolicy = explicit)) {
                        bodies++
                        (this as JdbcTransaction).registerInterceptor(object : StatementInterceptor {
                            override fun beforeCommit(transaction: Transaction) {
                                if (!afterCommit) throw SQLException("commit outcome unknown", "08006")
                            }

                            override fun afterCommit(transaction: Transaction) {
                                if (afterCommit) throw SQLException("post-commit interceptor failed", "40001")
                            }
                        })
                    }
                }
                assertEquals(1, bodies)
            }
        }
    }

    @Test
    fun `global after commit failure cannot cause replay or rollback hooks`() = runBlocking {
        pool().use { pool ->
            val manager = DatabaseTransactionManager(Database.connect(pool))
            var bodies = 0
            var rollbacks = 0
            manager.addAdapter(object : TransactionAdapter {
                override fun name() = "rollback observer"
                override suspend fun onPhase(phase: TransactionPhase, context: TransactionEventContext) {
                    if (phase == TransactionPhase.AFTER_ROLLBACK) rollbacks++
                }
            })
            assertFailsWith<SQLException> {
                manager.transaction(config = TransactionConfig(retryPolicy = explicit)) {
                    bodies++
                    putUserData(FailingGlobalCommitInterceptor.failAfterCommit, true)
                }
            }
            assertEquals(1, bodies)
            assertEquals(0, rollbacks)
        }
    }

    @Test
    fun `verified JDBC commit abort can replay the attempt`() = runBlocking {
        pool().use { pool ->
            val commits = AtomicInteger()
            val database = Database.connect(getNewConnection = {
                val connection = pool.connection
                java.lang.reflect.Proxy.newProxyInstance(
                    java.sql.Connection::class.java.classLoader,
                    arrayOf(java.sql.Connection::class.java),
                ) { _, method, arguments ->
                    if (method.name == "commit" && commits.incrementAndGet() == 1) {
                        throw SQLException("serialization failure", "40001")
                    }
                    try {
                        method.invoke(connection, *(arguments ?: emptyArray()))
                    } catch (e: java.lang.reflect.InvocationTargetException) {
                        throw e.targetException
                    }
                } as java.sql.Connection
            })
            val manager = DatabaseTransactionManager(database)
            var bodies = 0
            manager.transaction(config = TransactionConfig(retryPolicy = immediate)) { bodies++ }
            assertEquals(2, bodies)
            assertEquals(2, commits.get())
        }
    }

    @Test
    fun `burst of three times the pool completes on the default JDBC dispatcher`() = runBlocking {
        pool().use { pool ->
            // Explicit default (Dispatchers.IO) JDBC dispatcher; pool of 2, burst of 20 (10x).
            val manager = DatabaseTransactionManager(Database.connect(pool), jdbcDispatcher = Dispatchers.IO)
            val release = CompletableDeferred<Unit>()
            val bothHolding = CompletableDeferred<Unit>()
            val holders = AtomicInteger()
            val caller = Dispatchers.Default
            withTimeout(10_000) {
                val jobs = (1..20).map { index ->
                    async(caller) {
                        manager.transaction {
                            val root = this
                            manager.transaction { assertSame(root, this) }
                            if (holders.incrementAndGet() == 2) bothHolding.complete(Unit)
                            release.await()
                            delay(1)
                            (this as JdbcTransaction).exec("SELECT 1")
                            index
                        }
                    }
                }
                bothHolding.await()
                while (pool.hikariPoolMXBean.threadsAwaitingConnection < 18) delay(1)
                release.complete(Unit)
                assertEquals((1..20).toList(), jobs.awaitAll())
            }
        }
    }

    @Test
    fun `commit confirmed before the deadline still runs after commit once and succeeds`() = runBlocking {
        pool().use { pool ->
            val database = Database.connect(getNewConnection = {
                val connection = pool.connection
                java.lang.reflect.Proxy.newProxyInstance(
                    java.sql.Connection::class.java.classLoader,
                    arrayOf(java.sql.Connection::class.java),
                ) { _, method, arguments ->
                    try {
                        val value = method.invoke(connection, *(arguments ?: emptyArray()))
                        if (method.name == "commit") Thread.sleep(400)
                        value
                    } catch (e: java.lang.reflect.InvocationTargetException) {
                        throw e.targetException
                    }
                } as java.sql.Connection
            })
            val manager = DatabaseTransactionManager(database)
            val afterCommits = AtomicInteger()
            manager.afterCommit { afterCommits.incrementAndGet() }
            var bodies = 0
            val result = manager.transaction(
                config = TransactionConfig(timeout = 100.milliseconds, retryPolicy = explicit),
            ) {
                bodies++
                "done"
            }
            assertEquals("done", result)
            assertEquals(1, bodies)
            assertEquals(1, afterCommits.get())
        }
    }

    private fun DatabaseTransactionManager.afterCommit(block: suspend () -> Unit) {
        addAdapter(object : TransactionAdapter {
            override fun name() = "after commit observer"
            override suspend fun onPhase(phase: TransactionPhase, context: TransactionEventContext) {
                if (phase == TransactionPhase.AFTER_COMMIT) block()
            }
        })
    }

    private fun pool() = HikariDataSource(HikariConfig().apply {
        jdbcUrl = "jdbc:h2:mem:${UUID.randomUUID()};DB_CLOSE_DELAY=-1"
        maximumPoolSize = 2
        connectionTimeout = 5_000
    })
}

// Exposed invokes global interceptors before the manager's local afterCommit callback.
class FailingGlobalCommitInterceptor : org.jetbrains.exposed.v1.core.statements.GlobalStatementInterceptor {
    override fun keepUserDataInTransactionStoreOnCommit(
        userData: Map<org.jetbrains.exposed.v1.core.Key<*>, Any?>,
    ): Map<org.jetbrains.exposed.v1.core.Key<*>, Any?> =
        if (userData[failAfterCommit] == true) mapOf(failAfterCommit to true) else emptyMap()

    override fun afterCommit(transaction: Transaction) {
        if (transaction.getUserData(failAfterCommit) == true) {
            throw SQLException("post-commit interceptor failed", "40001")
        }
    }

    companion object {
        val failAfterCommit = org.jetbrains.exposed.v1.core.Key<Boolean>()
    }
}
