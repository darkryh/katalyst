package io.github.darkryh.katalyst.testing.core.nestedevents

import io.github.darkryh.katalyst.core.component.Component
import io.github.darkryh.katalyst.database.SqlExecutor
import io.github.darkryh.katalyst.events.DomainEvent
import io.github.darkryh.katalyst.events.EventHandler
import io.github.darkryh.katalyst.events.bus.EventBus
import io.github.darkryh.katalyst.testing.core.katalystTest
import io.github.darkryh.katalyst.transactions.manager.DatabaseTransactionManager
import kotlin.test.Test
import kotlin.test.assertEquals

class NestedEventsDiscoveryTest {
    @Test
    fun `discovered handlers inject the transaction-aware bus and commit a three-event chain`() = katalystTest({
        scan("io.github.darkryh.katalyst.testing.core.nestedevents")
        disableScheduler()
    }) {
        val sql = get<SqlExecutor>()
        sql.executeUpdate("CREATE TABLE discovered_chain (step INT PRIMARY KEY)")

        get<DatabaseTransactionManager>().transaction {
            sql.executeUpdate("INSERT INTO discovered_chain VALUES (0)")
            get<EventBus>().publish(ChainStarted)
            assertEquals(listOf(0), sql.steps())
        }

        assertEquals(listOf(0, 1, 2, 3), sql.steps())
    }
}

object ChainStarted : DomainEvent
object ChainContinued : DomainEvent
object ChainCompleted : DomainEvent

class StartChainHandler(private val sql: SqlExecutor, private val events: EventBus) :
    EventHandler<ChainStarted>, Component {
    override val eventType = ChainStarted::class

    override suspend fun handle(event: ChainStarted) {
        assertEquals(listOf(0), sql.steps())
        sql.executeUpdate("INSERT INTO discovered_chain VALUES (1)")
        events.publish(ChainContinued)
    }
}

class ContinueChainHandler(private val sql: SqlExecutor, private val events: EventBus) :
    EventHandler<ChainContinued>, Component {
    override val eventType = ChainContinued::class

    override suspend fun handle(event: ChainContinued) {
        assertEquals(listOf(0, 1), sql.steps())
        sql.executeUpdate("INSERT INTO discovered_chain VALUES (2)")
        events.publish(ChainCompleted)
    }
}

class CompleteChainHandler(private val sql: SqlExecutor) : EventHandler<ChainCompleted>, Component {
    override val eventType = ChainCompleted::class

    override suspend fun handle(event: ChainCompleted) {
        assertEquals(listOf(0, 1, 2), sql.steps())
        sql.executeUpdate("INSERT INTO discovered_chain VALUES (3)")
    }
}

private suspend fun SqlExecutor.steps(): List<Int> =
    query("SELECT step FROM discovered_chain ORDER BY step") { it.getInt(1) }
