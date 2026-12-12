package io.github.darkryh.katalyst.transactions.sideeffects

import io.github.darkryh.katalyst.events.DomainEvent
import io.github.darkryh.katalyst.testing.database.TestDatabase
import io.github.darkryh.katalyst.testing.database.TestDialect
import io.github.darkryh.katalyst.transactions.adapter.TransactionAdapter
import io.github.darkryh.katalyst.transactions.adapter.TransactionAdapterException
import io.github.darkryh.katalyst.transactions.adapter.TransactionAdapterRegistry
import io.github.darkryh.katalyst.transactions.config.TransactionConfig
import io.github.darkryh.katalyst.transactions.context.TransactionEventContext
import io.github.darkryh.katalyst.transactions.exception.TransactionTimeoutException
import io.github.darkryh.katalyst.transactions.hooks.TransactionPhase
import io.github.darkryh.katalyst.transactions.manager.DatabaseTransactionManager
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.dao.IntEntity
import org.jetbrains.exposed.v1.dao.IntEntityClass
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.util.UUID
import java.util.concurrent.TimeoutException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class SideEffectConfigH2Test : SideEffectConfigDatabaseTest(null)
class SideEffectConfigPostgresTest : SideEffectConfigDatabaseTest(TestDialect.POSTGRES)
class SideEffectConfigMysqlTest : SideEffectConfigDatabaseTest(TestDialect.MYSQL)
class SideEffectConfigMariaDbTest : SideEffectConfigDatabaseTest(TestDialect.MARIADB)

abstract class SideEffectConfigDatabaseTest(private val dialect: TestDialect?) {
    @Test
    fun `tolerated side effect SQL failure rolls back only that effect`() = withDatabase {
        val owner = Any()
        val seenDeferred = mutableListOf<Any>()
        registry.register(object : TransactionAdapter {
            override fun name() = "Deferred observer"
            override suspend fun onPhase(phase: TransactionPhase, context: TransactionEventContext) {
                if (phase == TransactionPhase.AFTER_COMMIT) seenDeferred.addAll(context.drainDeferred(owner))
            }
        })
        val earlier = QueuedEvent("earlier")
        effect("earlier") {
            write(2)
            context().queueEvent(earlier)
            context().defer(owner, "keep")
            SideEffectResult.Success()
        }
        effect("failing", SideEffectConfig("failing", failOnHandlerError = false)) {
            write(3)
            context().queueEvent(QueuedEvent("discard"))
            context().defer(owner, "discard")
            write(1)
            SideEffectResult.Success()
        }
        effect("later") {
            assertEquals(listOf(earlier), context().getPendingEvents())
            write(4)
            SideEffectResult.Success()
        }

        execute()

        assertEquals(listOf(1, 2, 4), rows())
        assertEquals(listOf<Any>("keep"), seenDeferred)
    }

    @Test
    fun `tolerated side effect retries from a clean savepoint after failed SQL`() = withDatabase {
        var attempts = 0
        val config = SideEffectConfig("retry", failOnHandlerError = false, maxRetries = 2, retryDelayMs = 0, isTransientError = { true })
        effect("retry", config) {
            if (++attempts == 1) {
                write(2)
                context().queueEvent(QueuedEvent("discard"))
                write(1)
            }
            assertEquals(emptyList(), context().getPendingEvents())
            write(3)
            SideEffectResult.Success()
        }

        execute()

        assertEquals(2, attempts)
        assertEquals(listOf(1, 3), rows())
    }

    @Test
    fun `default side effect SQL failure rolls back all writes`() = withDatabase {
        effect("failing") {
            write(2)
            write(1)
            SideEffectResult.Success()
        }

        assertFailsWith<TransactionAdapterException> { execute() }

        assertEquals(emptyList(), rows())
    }

    @Test
    fun `tolerated timeout is per side effect attempt and rolls back failed writes`() = withDatabase {
        var attempts = 0
        // The limit also counts real time, so it leaves room for slow SQL. The delay is virtual.
        val config = SideEffectConfig("slow", timeoutMs = 5_000, failOnHandlerError = false, maxRetries = 2, retryDelayMs = 0)
        effect("slow", config) {
            if (++attempts == 1) {
                write(2)
                delay(10_000)
                error("Timed out attempt continued")
            }
            write(3)
            delay(3_500)
            SideEffectResult.Success()
        }
        effect("exhausted", config.copy(sideEffectId = "exhausted", maxRetries = 1)) {
            write(5)
            delay(10_000)
            SideEffectResult.Success()
        }
        effect("later") {
            write(4)
            SideEffectResult.Success()
        }

        execute()

        assertEquals(2, attempts)
        assertEquals(listOf(1, 3, 4), rows())
    }

    @Test
    fun `strict side effect timeout rolls back and does not retry the transaction`() = withDatabase {
        var transactions = 0
        effect("slow", SideEffectConfig("slow", timeoutMs = 100, maxRetries = 1)) {
            write(2)
            delay(200)
            SideEffectResult.Success()
        }
        val failure = assertFailsWith<TransactionAdapterException> {
            manager.transaction {
                transactions++
                write(1)
            }
        }
        val timeout = assertIs<TimeoutException>(failure.cause)
        assertTrue(timeout.message.orEmpty().contains("slow"))
        assertTrue(timeout.message.orEmpty().contains("100"))
        assertEquals(1, transactions)
        assertEquals(emptyList(), rows())
    }

    @Test
    fun `side effect owned timeout retains its exception and skips retry classification`() = withDatabase {
        var classified = false
        val config = SideEffectConfig("own", timeoutMs = 100, isTransientError = {
            classified = true
            true
        })
        effect("own", config) {
            write(2)
            withTimeout(10) { delay(200) }
            SideEffectResult.Success()
        }

        val failure = assertFailsWith<TransactionAdapterException> { execute() }

        assertIs<TimeoutCancellationException>(failure.cause)
        assertFalse(classified)
        assertEquals(emptyList(), rows())
    }

    @Test
    fun `outer transaction timeout skips retry classification and rolls back tolerant side effects`() = withDatabase {
        var classified = false
        var laterRan = false
        val config = SideEffectConfig("slow", timeoutMs = 1000, failOnHandlerError = false, isTransientError = {
            classified = true
            true
        })
        effect("slow", config) {
            write(2)
            delay(200)
            SideEffectResult.Success()
        }
        effect("later") {
            laterRan = true
            SideEffectResult.Success()
        }

        assertFailsWith<TransactionTimeoutException> {
            manager.transaction(config = TransactionConfig(timeout = 100.milliseconds)) { write(1) }
        }

        assertFalse(classified)
        assertFalse(laterRan)
        assertEquals(emptyList(), rows())
    }

    @Test
    fun `explicit failed result rolls back tolerated side effect writes`() = withDatabase {
        effect("failed", SideEffectConfig("failed", failOnHandlerError = false, maxRetries = 1)) {
            write(2)
            SideEffectResult.Failed(IllegalStateException("failed"))
        }

        execute()

        assertEquals(listOf(1), rows())
    }

    @Test
    fun `tolerated side effect discards pending DAO writes and keeps earlier DAO work`() = withDatabase {
        effect("failed", SideEffectConfig("failed", failOnHandlerError = false)) {
            Write.new(2) { value = 20 }
            Write[1].value = 99
            error("failed with pending DAO writes")
        }
        effect("bad flush", SideEffectConfig("bad flush", failOnHandlerError = false)) {
            Write.new(1) { value = 99 }
            SideEffectResult.Success()
        }
        effect("later", SideEffectConfig("later", failOnHandlerError = false)) {
            assertEquals(10, Write[1].value)
            Write.new(3) { value = 30 }
            SideEffectResult.Success()
        }

        manager.transaction { Write.new(1) { value = 10 } }

        assertEquals(listOf(1, 3), rows())
    }

    @Test
    fun `failed savepoint rollback aborts even a noncritical side effect adapter`() = withDatabase {
        critical = false
        effect("failed", SideEffectConfig("failed", failOnHandlerError = false)) {
            TransactionManager.current().connection.rollback()
            error("savepoint is gone")
        }

        val failure = assertFailsWith<Exception> { execute() }

        assertTrue(generateSequence(failure as Throwable) { it.cause }.any {
            it.message.orEmpty().contains("savepoint", ignoreCase = true)
        })
        assertEquals(emptyList(), rows())
    }

    private fun withDatabase(test: suspend Fixture.() -> Unit) = runTest {
        val server = dialect?.let { TestDatabase.open(it) }
        server.use {
            val database = if (server == null) {
                Database.connect("jdbc:h2:mem:side_effect_config_${UUID.randomUUID()};DB_CLOSE_DELAY=-1", "org.h2.Driver")
            } else {
                Database.connect(server.url, server.dialect.driver, server.user, server.password)
            }
            try {
                transaction(database) { exec("CREATE TABLE side_effect_writes (id INT PRIMARY KEY, written_value INT)") }
                Fixture(database, StandardTestDispatcher(testScheduler)).test()
            } finally {
                transaction(database) { exec("DROP TABLE IF EXISTS side_effect_writes") }
                TransactionManager.closeAndUnregister(database)
            }
        }
    }

    private class Fixture(private val database: Database, dispatcher: CoroutineDispatcher) {
        var critical = true
        private val effects = mutableListOf<TransactionalSideEffect<Unit>>()
        private val adapter = object : TransactionalSideEffectAdapter<Unit>("Side effects") {
            override fun isCritical() = critical
            override fun getSideEffectsFromContext(context: TransactionEventContext) = effects.toList()
        }
        val registry = TransactionAdapterRegistry().apply { register(adapter) }
        val manager = DatabaseTransactionManager(database, registry, jdbcDispatcher = dispatcher)

        fun effect(id: String, config: SideEffectConfig? = null, action: suspend () -> SideEffectResult) {
            config?.let(adapter::configureSideEffect)
            effects.add(object : TransactionalSideEffect<Unit> {
                override val sideEffectId = id
                override val handlingMode = config?.handlingMode ?: SideEffectHandlingMode.SYNC_BEFORE_COMMIT
                override suspend fun execute(context: Unit) = action()
            })
        }

        suspend fun execute() = manager.transaction { write(1) }

        suspend fun context() = checkNotNull(currentCoroutineContext()[TransactionEventContext])

        fun write(id: Int) {
            TransactionManager.current().exec("INSERT INTO side_effect_writes (id) VALUES ($id)")
        }

        fun rows(): List<Int> = transaction(database) {
            exec("SELECT id FROM side_effect_writes ORDER BY id") { result ->
                buildList { while (result.next()) add(result.getInt(1)) }
            }!!
        }
    }

    private data class QueuedEvent(override val eventId: String) : DomainEvent

    private object Writes : IntIdTable("side_effect_writes") {
        val value = integer("written_value")
    }

    class Write(id: EntityID<Int>) : IntEntity(id) {
        companion object : IntEntityClass<Write>(Writes)
        var value by Writes.value
    }
}
