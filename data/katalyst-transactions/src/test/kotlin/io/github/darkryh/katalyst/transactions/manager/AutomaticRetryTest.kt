package io.github.darkryh.katalyst.transactions.manager

import io.github.darkryh.katalyst.transactions.config.BackoffStrategy
import io.github.darkryh.katalyst.transactions.config.RetryPolicy
import io.github.darkryh.katalyst.transactions.config.TransactionConfig
import io.github.darkryh.katalyst.transactions.telemetry.TransactionTelemetry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.DriverManager
import java.sql.SQLException
import java.sql.SQLTransientConnectionException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class AutomaticRetryTest {
    private val url = "jdbc:h2:mem:${UUID.randomUUID()};DB_CLOSE_DELAY=-1"

    @Test
    fun automaticWaitsGrowWithABoundedSpread() {
        val auto = TransactionConfig().retryPolicy
        assertEquals(listOf(5L, 10L, 20L, 40L, 80L, 80L), List(6) { auto.delayMillis(it, 0.5) })
        assertEquals(listOf(1000L, 2000L, 4000L), List(3) { auto.forFailure(true).delayMillis(it, 0.5) })
        for (attempt in 0..100) {
            val low = auto.delayMillis(attempt, 0.0)
            val high = auto.delayMillis(attempt, 1.0)
            assertTrue(low in 1L..high && high <= auto.maxDelayMs)
        }
        val linear = auto.copy(backoffStrategy = BackoffStrategy.LINEAR, jitterFactor = 0.0)
        assertEquals(listOf(5L, 10L, 15L, 20L), List(4) { linear.delayMillis(it) })
        assertEquals(0L, auto.copy(initialDelayMs = 0).delayMillis(10))
        assertEquals(0L, auto.copy(maxDelayMs = 0).delayMillis(10))
        assertFailsWith<IllegalArgumentException> { auto.copy(jitterFactor = Double.POSITIVE_INFINITY) }
        assertFailsWith<IllegalArgumentException> { auto.copy(maxDelayMs = -1) }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun checkoutAndBodyFailuresShareOneLimit() = runTest {
        val remaining = AtomicInteger()
        val database = Database.connect(getNewConnection = {
            if (remaining.getAndUpdate { (it - 1).coerceAtLeast(0) } > 0) {
                throw SQLTransientConnectionException("pool busy")
            }
            DriverManager.getConnection(url)
        })
        val manager = DatabaseTransactionManager(database)
        manager.transaction { (this as JdbcTransaction).exec("SELECT 1") }
        val policy = RetryPolicy.automatic().copy(maxRetries = 1)
        val failure = SQLException("deadlock", "40P01")
        val retries = TransactionTelemetry.retries
        remaining.set(1)
        var bodies = 0
        val caught = assertFailsWith<SQLException> {
            manager.transaction(config = TransactionConfig(retryPolicy = policy)) {
                bodies++
                throw failure
            }
        }
        assertSame(failure, caught)
        assertEquals(1, bodies)
        assertEquals(retries + 1, TransactionTelemetry.retries)
        assertTrue(testScheduler.currentTime in 900L..1100L)
    }

    @Test
    fun noRetryOnPermanentFailuresOrNestedCancellation() = runBlocking {
        val manager = DatabaseTransactionManager(Database.connect(url, driver = "org.h2.Driver"))
        val failures = listOf(
            SQLException("duplicate", "23505"),
            SQLException("constraint", "23000"),
            SQLException("lost connection during work", "08001"),
            SQLException("syntax", "42000"),
            IllegalArgumentException("invalid", SQLException("serialization", "40001")),
            SQLException("wrapped cancellation", "40001", CancellationException("stop")),
        )
        for (failure in failures) {
            var attempts = 0
            val thrown = assertFailsWith<Exception> {
                manager.transaction {
                    attempts++
                    throw failure
                }
            }
            // Coroutine stack-trace recovery can copy the exception and retain its original cause.
            assertEquals(failure::class, thrown::class)
            assertEquals(failure.message, thrown.message)
            assertTrue(thrown.causeChain().any { it === failure })
            assertEquals(1, attempts)
        }
    }

    @Test
    fun cancellationDuringBackoffStopsBeforeCheckout() = runBlocking {
        val manager = DatabaseTransactionManager(Database.connect(url, driver = "org.h2.Driver"))
        val scheduled = CompletableDeferred<Unit>()
        val policy = RetryPolicy(initialDelayMs = 10_000, retryIf = {
            scheduled.complete(Unit)
            true
        })
        val retries = TransactionTelemetry.retries
        var attempts = 0
        withTimeout(5.seconds) {
            val job = async(start = CoroutineStart.UNDISPATCHED) {
                manager.transaction(config = TransactionConfig(retryPolicy = policy, serializationKey = "account")) {
                    attempts++
                    throw SQLException("conflict", "40001")
                }
            }
            scheduled.await()
            job.cancelAndJoin()
            manager.transaction(config = TransactionConfig(serializationKey = "account")) { Unit }
        }
        assertEquals(1, attempts)
        assertEquals(retries, TransactionTelemetry.retries)
    }

    @Test
    fun deadlockRestartsButANewFailureEndsReplay() = runBlocking {
        val manager = DatabaseTransactionManager(Database.connect(url, driver = "org.h2.Driver"))
        val terminal = SQLException("duplicate", "23505")
        var attempts = 0
        val thrown = assertFailsWith<SQLException> {
            manager.transaction {
                if (++attempts == 1) throw SQLException("deadlock", "40P01")
                throw terminal
            }
        }
        assertEquals(2, attempts)
        assertSame(terminal, thrown)
    }
}
