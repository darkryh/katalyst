package io.github.darkryh.katalyst.database

import io.github.darkryh.katalyst.config.DatabaseConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

/** Pins: an executor must only join a transaction of its own database, never another pool's ambient one. */
class SqlExecutorDatabaseOwnershipTest {

    @Test
    fun `H2 executor writes to its own database under a foreign transaction`() =
        withDatabases(postgres = false, ::assertForeignWrite)

    @Test
    fun `PostgreSQL executor writes to its own database under a foreign transaction`() =
        withDatabases(postgres = true, ::assertForeignWrite)

    @Test
    fun `H2 executor shares commit and rollback with its own transaction`() =
        withDatabases(postgres = false, ::assertSharedTransaction)

    @Test
    fun `PostgreSQL executor shares commit and rollback with its own transaction`() =
        withDatabases(postgres = true, ::assertSharedTransaction)

    @Test
    fun `H2 foreign executor commits and rolls back independently`() =
        withDatabases(postgres = false, ::assertIndependentTransaction)

    @Test
    fun `PostgreSQL foreign executor commits and rolls back independently`() =
        withDatabases(postgres = true, ::assertIndependentTransaction)

    @Test
    fun `H2 nested suspend transactions restore the outer executor binding`() =
        withDatabases(postgres = false, ::assertNestedTransactions)

    @Test
    fun `PostgreSQL nested suspend transactions restore the outer executor binding`() =
        withDatabases(postgres = true, ::assertNestedTransactions)

    @Test
    fun `H2 concurrent suspend transactions keep their executor bindings`() =
        withDatabases(postgres = false, ::assertConcurrentTransactions)

    @Test
    fun `PostgreSQL concurrent suspend transactions keep their executor bindings`() =
        withDatabases(postgres = true, ::assertConcurrentTransactions)

    private fun assertForeignWrite(a: DatabaseFactory, b: DatabaseFactory) {
        val sqlA = a.createSqlExecutor()
        val sqlB = b.createSqlExecutor()
        transaction(a.database) {
            runBlocking { sqlB.executeUpdate("INSERT INTO orders VALUES (1)") }
        }
        runBlocking {
            assertEquals(emptyList<Int>() to listOf(1), sqlA.orderIds() to sqlB.orderIds())
        }
    }

    private fun assertSharedTransaction(a: DatabaseFactory, b: DatabaseFactory) {
        val sqlA = a.createSqlExecutor()
        runBlocking {
            suspendTransaction(a.database) {
                exec("INSERT INTO orders VALUES (1)")
                sqlA.executeUpdate("INSERT INTO orders VALUES (2)")
                assertEquals(listOf(1, 2), sqlA.orderIds())
            }
            assertFailsWith<Rollback> {
                suspendTransaction(a.database) {
                    exec("INSERT INTO orders VALUES (3)")
                    sqlA.executeUpdate("INSERT INTO orders VALUES (4)")
                    assertEquals(listOf(1, 2, 3, 4), sqlA.orderIds())
                    throw Rollback()
                }
            }
            assertEquals(listOf(1, 2), sqlA.orderIds())
            assertEquals(emptyList(), b.createSqlExecutor().orderIds())
        }
    }

    private fun assertIndependentTransaction(a: DatabaseFactory, b: DatabaseFactory) {
        val sqlA = a.createSqlExecutor()
        val sqlB = b.createSqlExecutor()
        runBlocking {
            assertFailsWith<Rollback> {
                suspendTransaction(a.database) {
                    exec("INSERT INTO orders VALUES (1)")
                    sqlB.executeUpdate("INSERT INTO orders VALUES (2)")
                    val failure = Rollback()
                    val wrapped = assertFailsWith<SqlExecutionException> {
                        sqlB.withConnection { jdbc ->
                            jdbc.createStatement().use { it.executeUpdate("INSERT INTO orders VALUES (3)") }
                            throw failure
                        }
                    }
                    assertTrue(generateSequence<Throwable>(wrapped) { it.cause }.any { it === failure })
                    assertEquals(listOf(1), sqlA.orderIds())
                    assertEquals(listOf(2), sqlB.orderIds())
                    throw Rollback()
                }
            }
            assertEquals(emptyList(), sqlA.orderIds())
            assertEquals(listOf(2), sqlB.orderIds())
        }
    }

    private fun assertNestedTransactions(a: DatabaseFactory, b: DatabaseFactory) {
        val sqlA = a.createSqlExecutor()
        val sqlB = b.createSqlExecutor()
        runBlocking {
            assertFailsWith<Rollback> {
                suspendTransaction(a.database) {
                    sqlA.executeUpdate("INSERT INTO orders VALUES (1)")
                    withContext(Dispatchers.Default) {
                        suspendTransaction(b.database) {
                            sqlB.executeUpdate("INSERT INTO orders VALUES (2)")
                            sqlA.executeUpdate("INSERT INTO orders VALUES (3)")
                            assertEquals(listOf(2), sqlB.orderIds())
                        }
                    }
                    assertSame(connection.connection as Connection, sqlA.withConnection { it })
                    throw Rollback()
                }
            }
            assertEquals(listOf(3), sqlA.orderIds())
            assertEquals(listOf(2), sqlB.orderIds())
        }
    }

    private fun assertConcurrentTransactions(a: DatabaseFactory, b: DatabaseFactory) {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { worker ->
            runBlocking {
                withTimeout(10_000) {
                    val aReady = CompletableDeferred<Unit>()
                    val bReady = CompletableDeferred<Unit>()
                    val sqlA = a.createSqlExecutor()
                    val sqlB = b.createSqlExecutor()
                    val first = async(worker) {
                        suspendTransaction(a.database) {
                            aReady.complete(Unit)
                            bReady.await()
                            assertSame(connection.connection as Connection, sqlA.withConnection { it })
                            sqlB.executeUpdate("INSERT INTO orders VALUES (1)")
                        }
                    }
                    val second = async(worker) {
                        suspendTransaction(b.database) {
                            bReady.complete(Unit)
                            aReady.await()
                            assertSame(connection.connection as Connection, sqlB.withConnection { it })
                            sqlA.executeUpdate("INSERT INTO orders VALUES (2)")
                        }
                    }
                    awaitAll(first, second)
                    assertEquals(listOf(2), sqlA.orderIds())
                    assertEquals(listOf(1), sqlB.orderIds())
                }
            }
        }
    }

    private fun withDatabases(postgres: Boolean, check: (DatabaseFactory, DatabaseFactory) -> Unit) {
        val prefix = "sql_owner_" + UUID.randomUUID().toString().replace("-", "")
        val names = listOf("${prefix}_a", "${prefix}_b")
        fun openPools(config: (String) -> DatabaseConfig) {
            DatabaseFactory.create(config(names[0])).use { a ->
                DatabaseFactory.create(config(names[1])).use { b ->
                    runBlocking {
                        for (factory in listOf(a, b)) {
                            factory.createSqlExecutor().executeUpdate("CREATE TABLE orders (id INTEGER PRIMARY KEY)")
                        }
                    }
                    check(a, b)
                }
            }
        }
        if (!postgres) {
            openPools { DatabaseConfig("jdbc:h2:mem:$it", "org.h2.Driver", "sa", "") }
            return
        }

        val url = System.getenv("KATALYST_TEST_POSTGRES_URL")
        if (url == null && System.getenv("KATALYST_TEST_REQUIRE_DATABASES") == "true") {
            fail("KATALYST_TEST_POSTGRES_URL is required when KATALYST_TEST_REQUIRE_DATABASES=true")
        }
        assumeTrue(url != null, "no scratch PostgreSQL configured")
        val user = System.getenv("KATALYST_TEST_POSTGRES_USER").orEmpty()
        val password = System.getenv("KATALYST_TEST_POSTGRES_PASSWORD").orEmpty()
        DriverManager.getConnection(url!!, user, password).use { connection ->
            connection.createStatement().use { admin ->
                try {
                    names.forEach { admin.execute("CREATE SCHEMA $it") }
                    val separator = if ('?' in url) '&' else '?'
                    openPools { DatabaseConfig("$url${separator}currentSchema=$it", "org.postgresql.Driver", user, password) }
                } finally {
                    names.forEach { admin.execute("DROP SCHEMA IF EXISTS $it CASCADE") }
                }
            }
        }
    }

    private suspend fun SqlExecutor.orderIds() = query("SELECT id FROM orders ORDER BY id") { it.getInt(1) }

    private class Rollback : RuntimeException()
}
