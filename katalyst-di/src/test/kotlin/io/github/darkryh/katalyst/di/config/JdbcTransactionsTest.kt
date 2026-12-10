package io.github.darkryh.katalyst.di.config

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.github.darkryh.katalyst.config.DatabaseConfig
import io.github.darkryh.katalyst.transactions.manager.DatabaseTransactionManager
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JdbcTransactionsTest {
    private val config = DatabaseConfig("jdbc:h2:mem:jdbc-dispatcher", "org.h2.Driver", "sa", "")

    @Test
    fun `default parallelism has a floor of 64 and scales to twice the pool size`() {
        assertParallelism(createJdbcDispatcher(config), 64)
        assertParallelism(createJdbcDispatcher(config.copy(maxPoolSize = 33)), 66)
    }

    @Test
    fun `explicit parallelism is applied and warns only below twice the pool size`() {
        val logger = LoggerFactory.getLogger(DatabaseTransactionManager::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            createJdbcDispatcher(config)
            createJdbcDispatcher(config.copy(jdbcParallelism = 20))
            assertParallelism(createJdbcDispatcher(config.copy(jdbcParallelism = 3)), 3)

            val warnings = appender.list.filter { it.level == Level.WARN }
            assertEquals(1, warnings.size)
            assertTrue(warnings.single().formattedMessage.contains("jdbcParallelism (3) is below twice maxPoolSize (20)"))
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
    }

    private fun assertParallelism(dispatcher: CoroutineDispatcher, expected: Int) = runBlocking {
        val atCapacity = CountDownLatch(expected)
        val extraWorker = CountDownLatch(1)
        val release = CountDownLatch(1)

        repeat(expected) {
            launch(dispatcher) {
                atCapacity.countDown()
                check(release.await(10, SECONDS))
            }
        }
        try {
            assertTrue(atCapacity.await(5, SECONDS), "Expected $expected concurrent tasks")
            launch(dispatcher) { extraWorker.countDown() }
            assertFalse(extraWorker.await(100, MILLISECONDS), "Dispatcher exceeded $expected concurrent tasks")
        } finally {
            release.countDown()
        }
        assertTrue(extraWorker.await(5, SECONDS), "Queued task did not start when a slot opened")
    }
}
