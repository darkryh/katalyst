package io.github.darkryh.katalyst.transactions.manager

import io.github.darkryh.katalyst.transactions.config.BackoffStrategy
import io.github.darkryh.katalyst.transactions.hooks.TransactionPhase
import io.github.darkryh.katalyst.transactions.adapter.TransactionAdapter
import io.github.darkryh.katalyst.transactions.context.TransactionEventContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.yield
import io.github.darkryh.katalyst.transactions.config.RetryPolicy
import io.github.darkryh.katalyst.transactions.config.TransactionConfig
import io.github.darkryh.katalyst.transactions.exception.TransactionTimeoutException
import io.github.darkryh.katalyst.transactions.workflow.CurrentWorkflowContext
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import java.util.concurrent.Executors
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager as ExposedTransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.sql.SQLException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertNotEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.DurationUnit
import kotlin.time.toDuration

class DatabaseTransactionManagerJoinBehaviorTest {

    @Test
    fun `workflow context is restored on original worker after dispatcher hop`() = runBlocking {
        val worker = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val other = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        try {
            val hopped = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val manager = DatabaseTransactionManager(testDatabase("workflow_hop"), jdbcDispatcher = worker)
            val root = async(worker) {
                manager.transaction(workflowId = "hopped") {
                    withContext(other) {
                        assertEquals("hopped", CurrentWorkflowContext.get())
                        manager.transaction { assertEquals("hopped", CurrentWorkflowContext.get()) }
                        hopped.complete(Unit)
                        release.await()
                    }
                }
            }
            hopped.await()
            try {
                withContext(worker) { assertNull(CurrentWorkflowContext.get()) }
            } finally {
                release.complete(Unit)
            }
            root.await()
            withContext(worker) { assertNull(CurrentWorkflowContext.get()) }
        } finally {
            worker.close()
            other.close()
        }
    }

    @Test
    fun `inner timeout is not converted to transaction timeout`() = runBlocking {
        val manager = DatabaseTransactionManager(testDatabase("inner_timeout"))
        assertFailsWith<TimeoutCancellationException> {
            manager.transaction {
                withTimeout(1) { awaitCancellation() }
            }
        }
    }

    @Test
    fun `rollback hooks can suspend after transaction cancellation`() = runBlocking {
        val manager = DatabaseTransactionManager(testDatabase("cancel_rollback_hooks"))
        val phases = mutableListOf<TransactionPhase>()
        manager.addAdapter(object : TransactionAdapter {
            override fun name() = "rollback observer"
            override suspend fun onPhase(
                phase: TransactionPhase,
                context: TransactionEventContext,
            ) {
                if (phase == TransactionPhase.ON_ROLLBACK ||
                    phase == TransactionPhase.AFTER_ROLLBACK) {
                    yield()
                    phases.add(phase)
                }
            }
        })
        val started = CompletableDeferred<Unit>()
        val job = launch {
            manager.transaction {
                started.complete(Unit)
                awaitCancellation()
            }
        }
        started.await()
        job.cancel()
        job.join()
        assertEquals(listOf(
            TransactionPhase.ON_ROLLBACK,
            TransactionPhase.AFTER_ROLLBACK,
        ), phases)
    }

    @Test
    fun `nested transaction joins same active transaction scope`() = runBlocking {
        val database = testDatabase("nested_join_same_scope")
        val manager = DatabaseTransactionManager(database)

        manager.transaction {
            val outerIdentity = System.identityHashCode(this)

            val nestedIdentity = manager.transaction {
                System.identityHashCode(this)
            }

            assertEquals(outerIdentity, nestedIdentity)
        }
    }

    @Test
    fun `nested manager on a different database runs its own transaction and adapters`() = runBlocking {
        val databaseA = testDatabase("manager_ownership_a")
        val databaseB = testDatabase("manager_ownership_b")
        val managerA = DatabaseTransactionManager(databaseA)
        val managerB = DatabaseTransactionManager(databaseB)
        val phasesA = mutableListOf<TransactionPhase>()
        val phasesB = mutableListOf<TransactionPhase>()
        fun observe(manager: DatabaseTransactionManager, database: Database, phases: MutableList<TransactionPhase>) {
            manager.addAdapter(object : TransactionAdapter {
                override fun name() = "database ownership observer"
                override suspend fun onPhase(phase: TransactionPhase, context: TransactionEventContext) {
                    phases.add(phase)
                    if (phase == TransactionPhase.AFTER_BEGIN || phase == TransactionPhase.BEFORE_COMMIT) {
                        assertSame(database, ExposedTransactionManager.current().db)
                    }
                }
            })
        }
        try {
            observe(managerA, databaseA, phasesA)
            observe(managerB, databaseB, phasesB)
            for (database in listOf(databaseA, databaseB)) {
                transaction(database) { exec("CREATE TABLE orders (id INTEGER PRIMARY KEY)") }
            }

            val rollback = IllegalStateException("rollback A")
            val thrown = assertFailsWith<IllegalStateException> {
                managerA.transaction {
                    val outer = this as JdbcTransaction
                    outer.exec("INSERT INTO orders VALUES (1)")
                    managerB.transaction {
                        assertSame(databaseB, db)
                        (this as JdbcTransaction).exec("INSERT INTO orders VALUES (2)")
                    }
                    assertSame(outer, ExposedTransactionManager.current())
                    throw rollback
                }
            }
            assertEquals(rollback.message, thrown.message)

            assertEquals(
                listOf(
                    TransactionPhase.BEFORE_BEGIN, TransactionPhase.AFTER_BEGIN,
                    TransactionPhase.ON_ROLLBACK, TransactionPhase.AFTER_ROLLBACK,
                ),
                phasesA,
            )
            assertEquals(
                listOf(
                    TransactionPhase.BEFORE_BEGIN, TransactionPhase.AFTER_BEGIN,
                    TransactionPhase.BEFORE_COMMIT_VALIDATION, TransactionPhase.BEFORE_COMMIT, TransactionPhase.AFTER_COMMIT,
                ),
                phasesB,
            )
            fun orderIds(database: Database) = transaction(database) {
                exec("SELECT id FROM orders ORDER BY id") { rows ->
                    buildList { while (rows.next()) add(rows.getInt(1)) }
                }
            }
            assertEquals(emptyList(), orderIds(databaseA))
            assertEquals(listOf(2), orderIds(databaseB))
        } finally {
            for (database in listOf(databaseA, databaseB)) {
                transaction(database) { exec("DROP TABLE IF EXISTS orders") }
                ExposedTransactionManager.closeAndUnregister(database)
            }
        }
    }

    @Test
    fun `sequential root transactions use different transaction instances`() = runBlocking {
        val database = testDatabase("sequential_root_transactions")
        val manager = DatabaseTransactionManager(database)

        var firstIdentity = 0
        var secondIdentity = 0

        manager.transaction {
            firstIdentity = System.identityHashCode(this)
        }
        manager.transaction {
            secondIdentity = System.identityHashCode(this)
        }

        assertNotEquals(firstIdentity, secondIdentity)
    }

    @Test
    fun `workflow context is cleared after successful transaction`() = runBlocking {
        val database = testDatabase("workflow_context_cleanup")
        val manager = DatabaseTransactionManager(database)

        CurrentWorkflowContext.clear()
        assertNull(CurrentWorkflowContext.get())

        manager.transaction {
            // no-op
        }

        assertNull(CurrentWorkflowContext.get())
        CurrentWorkflowContext.clear()
    }

    @Test
    fun `existing outer workflow context is restored after transaction`() = runBlocking {
        val database = testDatabase("workflow_context_restore")
        val manager = DatabaseTransactionManager(database)

        CurrentWorkflowContext.set("outer-workflow")
        manager.transaction {
            assertEquals("outer-workflow", CurrentWorkflowContext.get())
        }
        assertEquals("outer-workflow", CurrentWorkflowContext.get())
        CurrentWorkflowContext.clear()
    }

    @Test
    fun `transient failure retries and succeeds while cleaning workflow context`() = runBlocking {
        val database = testDatabase("retry_then_success")
        val manager = DatabaseTransactionManager(database)
        var attempts = 0

        val result = manager.transaction(
            config = TransactionConfig(
                retryPolicy = RetryPolicy(maxRetries = 1)
            )
        ) {
            attempts++
            if (attempts == 1) {
                throw RuntimeException("wrapped", SQLException("serialization failure", "40001"))
            }
            "ok"
        }

        assertEquals("ok", result)
        assertEquals(2, attempts)
        assertNull(CurrentWorkflowContext.get())
    }

    @Test
    fun `closed connection fails the enclosing attempt without opening a nested root`() = runBlocking {
        val manager = DatabaseTransactionManager(testDatabase("closed_join"))
        assertFailsWith<SQLException> {
            manager.transaction {
                val root = this as JdbcTransaction
                root.connection.close()
                manager.transaction {
                    assertSame(root, this)
                    (this as JdbcTransaction).exec("SELECT 1")
                }
            }
        }
        Unit
    }

    @Test
    fun `nullable transaction result returns null without timeout retry`() = runBlocking {
        val database = testDatabase("nullable_result_without_timeout")
        val manager = DatabaseTransactionManager(database)
        var attempts = 0

        val result: String? = manager.transaction(
            config = TransactionConfig(
                retryPolicy = RetryPolicy(maxRetries = 2)
            )
        ) {
            attempts++
            null
        }

        assertNull(result)
        assertEquals(1, attempts)
        assertNull(CurrentWorkflowContext.get())
    }

    @Test
    fun `real timeout still maps to TransactionTimeoutException and retries`() = runTest {
        val database = testDatabase("real_timeout_retry")
        val manager = DatabaseTransactionManager(database, jdbcDispatcher = StandardTestDispatcher(testScheduler))
        var attempts = 0

        val exception = assertFailsWith<TransactionTimeoutException> {
            manager.transaction(
                config = TransactionConfig(
                    timeout = 10.toDuration(DurationUnit.MILLISECONDS),
                    retryPolicy = RetryPolicy(
                        maxRetries = 1,
                        retryableExceptions = setOf(TransactionTimeoutException::class),
                        backoffStrategy = BackoffStrategy.IMMEDIATE
                    )
                )
            ) {
                attempts++
                awaitCancellation()
            }
        }

        assertTrue(exception.message?.contains("Transaction timeout") == true)
        assertEquals(2, attempts)
        assertNull(CurrentWorkflowContext.get())
    }

    @Test
    fun `timeout on first attempt then nullable success returns null`() = runTest {
        val database = testDatabase("timeout_then_nullable_success")
        val manager = DatabaseTransactionManager(database, jdbcDispatcher = StandardTestDispatcher(testScheduler))
        var attempts = 0

        val result: String? = manager.transaction(
            config = TransactionConfig(
                timeout = 150.toDuration(DurationUnit.MILLISECONDS),
                retryPolicy = RetryPolicy(
                    maxRetries = 1,
                    retryableExceptions = setOf(TransactionTimeoutException::class),
                    backoffStrategy = BackoffStrategy.IMMEDIATE
                )
            )
        ) {
            attempts++
            if (attempts == 1) {
                awaitCancellation()
            } else {
                null
            }
        }

        assertNull(result)
        assertEquals(2, attempts)
        assertNull(CurrentWorkflowContext.get())
    }

    private fun testDatabase(name: String): Database {
        return Database.connect(
            url = "jdbc:h2:mem:$name;DB_CLOSE_DELAY=-1;MODE=PostgreSQL",
            driver = "org.h2.Driver"
        )
    }
}
