package multimodule.feature

import multimodule.core.Widget
import multimodule.core.WidgetRepository
import io.github.darkryh.katalyst.testing.core.concurrently
import io.github.darkryh.katalyst.testing.core.inMemoryDatabaseConfig
import io.github.darkryh.katalyst.testing.core.katalystTest
import io.github.darkryh.katalyst.testing.core.katalystTestEnvironment
import io.github.darkryh.katalyst.transactions.config.TransactionConfig
import io.github.darkryh.katalyst.transactions.config.TransactionIsolationLevel
import io.github.darkryh.katalyst.transactions.exception.TransactionTimeoutException
import io.github.darkryh.katalyst.transactions.manager.DatabaseTransactionManager
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

class ConsumerScenariosTest {
    @Test
    fun dependencyPackagesLinkByDefault() = runTest {
        katalystTestEnvironment {
            database(inMemoryDatabaseConfig())
            scan("multimodule.core", "multimodule.feature")
        }.use { env ->
            val feature = env.get<FeatureService>()
            feature.create("dependency-coverage")
            assertEquals(setOf("dependency-coverage"), feature.names())
            println("FEATURE_DEFAULT_COVERAGE_OK")
        }
    }

    @Test
    fun coroutineRunTestAllowsBlockingJdbcWork() = runTest {
        katalystTestEnvironment {
            database(inMemoryDatabaseConfig())
            scan("multimodule.core", "multimodule.feature")
        }.use { env ->
            val txManager = env.get<DatabaseTransactionManager>()
            val repository = env.get<WidgetRepository>()
            val id = txManager.transaction {
                Thread.sleep(50)
                repository.save(Widget(name = "run-test")).id
            }
            assertNotNull(id)
            assertEquals(setOf("run-test"), env.get<FeatureService>().names())
            println("RUN_TEST_BLOCKING_JDBC_OK")
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun jdbcTimeoutUnderRunTestUsesWallClock() = runTest {
        katalystTestEnvironment {
            database(inMemoryDatabaseConfig())
            scan("multimodule.core", "multimodule.feature")
        }.use { env ->
            val txManager = env.get<DatabaseTransactionManager>()
            val timeout = 200.milliseconds
            val start = TimeSource.Monotonic.markNow()
            val failure = assertFailsWith<TransactionTimeoutException> {
                txManager.transaction(config = TransactionConfig(timeout = timeout)) {
                    Thread.sleep(1_000)
                }
            }
            val elapsed = start.elapsedNow()
            assertEquals(timeout, failure.timeout)
            assertEquals(0L, testScheduler.currentTime)
            assertTrue(elapsed >= timeout)
            println("RUN_TEST_WALL_CLOCK_TIMEOUT_OK elapsed=$elapsed virtualMs=0")
        }
    }

    @Test
    fun katalystTestBootsRealEnvironment() = katalystTest({
        database(inMemoryDatabaseConfig())
        scan("multimodule.core", "multimodule.feature")
    }) {
        val service = get<FeatureService>()
        service.create("katalyst-test")
        assertEquals(setOf("katalyst-test"), service.names())
        println("KATALYST_TEST_OK")
    }

    @Test
    fun concurrentlyCommitsEightServiceWrites() = katalystTest({
        database(inMemoryDatabaseConfig())
        scan("multimodule.core", "multimodule.feature")
    }) {
        val env = this
        val service = env.get<FeatureService>()
        val ids = env.concurrently(8) { index -> service.create("concurrent-$index") }
            .map { it.getOrThrow() }
        assertEquals(8, ids.toSet().size)
        assertEquals((0 until 8).map { "concurrent-$it" }.toSet(), service.names())
        println("CONCURRENT_INSERTS_OK count=8")
    }

    @Test
    fun readCommittedOverridesRepeatableReadPoolDefault() = katalystTest({
        database(inMemoryDatabaseConfig())
        scan("multimodule.core", "multimodule.feature")
    }) {
        val txManager = get<DatabaseTransactionManager>()
        val inherited = txManager.transaction {
            ((this as JdbcTransaction).connection.connection as Connection).transactionIsolation
        }
        val explicit = txManager.transaction(
            config = TransactionConfig(isolationLevel = TransactionIsolationLevel.READ_COMMITTED),
        ) {
            ((this as JdbcTransaction).connection.connection as Connection).transactionIsolation
        }
        assertEquals(Connection.TRANSACTION_REPEATABLE_READ, inherited)
        assertEquals(Connection.TRANSACTION_READ_COMMITTED, explicit)
        println("JDBC_ISOLATION_OK inherited=$inherited explicit=$explicit")
    }
}
