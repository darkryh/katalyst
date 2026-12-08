package io.github.darkryh.katalyst.transactions.workflow

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.test.runTest
import org.slf4j.LoggerFactory
import kotlin.test.Test
import kotlin.test.assertEquals

class WorkflowRecoveryJobTest {
    @Test
    fun `legacy stores still recover and log the non atomic claim fallback once`() = runTest {
        val logger = LoggerFactory.getLogger(WorkflowStateManager::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            val store = TestWorkflowStateManager()
            val job = WorkflowRecoveryJob(
                store, TestOperationLog(), TestUndoEngine(), RecoveryJobConfig(delayBetweenRecoveriesMs = 0),
            )
            store.startWorkflow("legacy", "example")
            store.failWorkflow("legacy", 0, "failed")

            repeat(2) {
                val scan = job.scanAndRecover()
                assertEquals(1, scan.workflowsFailed)
                assertEquals("legacy", scan.errors.single().workflowId)
            }
            val fallback = appender.list.single { it.formattedMessage.contains("legacy non-atomic") }
            assertEquals(Level.INFO, fallback.level)
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
    }
}
