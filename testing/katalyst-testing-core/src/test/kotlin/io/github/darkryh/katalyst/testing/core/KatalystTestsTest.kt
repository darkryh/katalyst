package io.github.darkryh.katalyst.testing.core

import io.github.darkryh.katalyst.core.di.KatalystContainerProvider
import io.github.darkryh.katalyst.database.DatabaseFactory
import io.github.darkryh.katalyst.database.SqlExecutor
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

class KatalystTestsTest {
    @Test
    fun `environment database and SQL executor see the same H2 data`() {
        katalystTest(configure = { disableDefaultFeatures() }) {
            val env = this
            transaction(env.database) {
                exec("CREATE TABLE test_messages (message VARCHAR(32) NOT NULL)")
                exec("INSERT INTO test_messages (message) VALUES ('from Exposed')")
            }

            val message = env.get<SqlExecutor>().queryOne("SELECT message FROM test_messages") {
                it.getString(1)
            }
            assertEquals("from Exposed", message)
        }
    }

    @Test
    fun `katalystTest closes the environment when the test block throws`() {
        val failure = IllegalStateException("test block failed")
        lateinit var factory: DatabaseFactory

        val thrown = assertFailsWith<IllegalStateException> {
            katalystTest(configure = { disableDefaultFeatures() }) {
                factory = get<DatabaseFactory>()
                assertFalse(factory.poolSnapshot().closed)
                throw failure
            }
        }

        assertEquals(failure.message, thrown.message)
        assertTrue(factory.poolSnapshot().closed)
        assertNull(KatalystContainerProvider.currentOrNull())
    }

    @Test
    fun `runTest applies a real deadline and leaves the environment open`() {
        katalystTestEnvironment { disableDefaultFeatures() }.use { env ->
            val timeout = 50.milliseconds
            val start = TimeSource.Monotonic.markNow()
            assertFailsWith<TimeoutCancellationException> {
                env.runTest(timeout) { awaitCancellation() }
            }

            assertTrue(start.elapsedNow() >= timeout)
            assertFalse(env.get<DatabaseFactory>().poolSnapshot().closed)
        }
    }

    @Test
    fun `concurrently uses parallel threads and returns results in index order`() {
        val times = 4
        val ready = CyclicBarrier(times)
        val failure = IllegalStateException("worker 1 failed")

        katalystTest(configure = { disableDefaultFeatures() }) {
            val results = concurrently(times) { index ->
                ready.await(5, SECONDS)
                if (index == 1) throw failure
                index * 10
            }

            assertEquals(listOf(0, null, 20, 30), results.map { it.getOrNull() })
            assertSame(failure, results[1].exceptionOrNull())
            assertFailsWith<IllegalArgumentException> {
                concurrently(0) { error("No worker should be started") }
            }
        }
    }
}
