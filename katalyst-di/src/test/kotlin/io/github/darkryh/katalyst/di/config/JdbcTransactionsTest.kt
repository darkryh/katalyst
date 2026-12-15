package io.github.darkryh.katalyst.di.config

import io.github.darkryh.katalyst.config.DatabaseConfig
import kotlin.test.Test
import kotlin.test.assertEquals

class JdbcTransactionsTest {
    private val config = DatabaseConfig("jdbc:h2:mem:jdbc-dispatcher", "org.h2.Driver", "sa", "")

    @Test
    fun `runnable JDBC work follows CPU and pool capacity`() {
        assertEquals(2, jdbcWorkerCount(config, processors = 1))
        assertEquals(5, jdbcWorkerCount(config, processors = 4))
        assertEquals(10, jdbcWorkerCount(config, processors = Int.MAX_VALUE))
        assertEquals(10, jdbcWorkerCount(config, processors = 32))
        assertEquals(2, jdbcWorkerCount(config.copy(maxPoolSize = 1, minIdleConnections = 1), processors = 8))
    }

    @Test
    fun `an explicit worker count overrides CPU sizing`() {
        assertEquals(1, jdbcWorkerCount(config.copy(jdbcParallelism = 1), processors = 4))
        assertEquals(24, jdbcWorkerCount(config.copy(jdbcParallelism = 24), processors = 4))
    }
}
