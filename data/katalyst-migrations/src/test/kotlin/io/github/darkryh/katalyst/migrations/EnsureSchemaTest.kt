package io.github.darkryh.katalyst.migrations

import io.github.darkryh.katalyst.config.DatabaseConfig
import io.github.darkryh.katalyst.database.DatabaseFactory
import io.github.darkryh.katalyst.migrations.options.MigrationOptions
import io.github.darkryh.katalyst.migrations.runner.MigrationRunner
import io.github.darkryh.katalyst.migrations.runner.MigrationState
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.exists
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EnsureSchemaTest {
    private val database = h2Factory()
    private val runner = MigrationRunner(database, MigrationOptions())

    @AfterTest
    fun closeDatabase() = database.close()

    @Test
    fun `migration creates its target before backfilling it and records success`() {
        transaction(database.database) {
            exec("CREATE TABLE old_items (id INT PRIMARY KEY)")
            exec("INSERT INTO old_items VALUES (7)")
        }
        val migration = migration {
            assertTrue(ensureSchema(NewItems).any { it.startsWith("CREATE TABLE") })
            TransactionManager.current().exec("INSERT INTO new_items (id) SELECT id FROM old_items")
        }

        runner.runMigrations(listOf(migration))

        transaction(database.database) {
            val id = exec("SELECT id FROM new_items") { rs ->
                rs.next()
                rs.getInt(1)
            }
            assertEquals(7, id)
        }
        assertEquals(MigrationState.APPLIED, runner.status(listOf(migration)).migrations.single().state)
    }

    @Test
    fun `existing table produces no statements and executes no SQL`() {
        transaction(database.database) { exec("CREATE TABLE new_items (id INT PRIMARY KEY)") }
        val migration = migration {
            val tx = TransactionManager.current()
            val before = tx.statementCount
            assertTrue(ensureSchema(NewItems).isEmpty())
            assertEquals(before, tx.statementCount)
        }

        runner.runMigrations(listOf(migration))
    }

    @Test
    fun `missing nullable column and its index are added with existing rows intact`() {
        transaction(database.database) {
            exec("CREATE TABLE new_items (id INT PRIMARY KEY)")
            exec("INSERT INTO new_items VALUES (7)")
        }
        val migration = migration {
            val statements = ensureSchema(ItemsWithNote)
            assertEquals(ItemsWithNote.note.ddl, statements.take(1))
            assertEquals(ItemsWithNote.indices.single().createStatement(), statements.drop(1))
        }

        runner.runMigrations(listOf(migration))

        transaction(database.database) {
            exec("SELECT id, note FROM new_items") {
                assertTrue(it.next())
                assertEquals(7, it.getInt("id"))
                assertNull(it.getString("note"))
                assertFalse(it.next())
            }
        }
    }

    @Test
    fun `existing column type and extra column are preserved`() {
        transaction(database.database) {
            exec("CREATE TABLE new_items (id VARCHAR(20) PRIMARY KEY, legacy INT)")
            exec("INSERT INTO new_items VALUES ('text-id', 7)")
        }
        val migration = migration { assertTrue(ensureSchema(NewItems).isEmpty()) }

        runner.runMigrations(listOf(migration))

        transaction(database.database) {
            exec("SELECT id, legacy FROM new_items") {
                assertTrue(it.next())
                assertEquals("text-id", it.getString("id"))
                assertEquals(7, it.getInt("legacy"))
            }
        }
    }

    @Test
    fun `H2 keeps implicitly committed DDL but rolls back the backfill and leaves migration pending`() {
        val migration = migration {
            ensureSchema(NewItems)
            TransactionManager.current().exec("INSERT INTO new_items VALUES (7)")
            error("backfill failed")
        }

        assertFailsWith<IllegalStateException> { runner.runMigrations(listOf(migration)) }
        assertEquals(MigrationState.PENDING, runner.status(listOf(migration)).migrations.single().state)
        transaction(database.database) {
            assertTrue(NewItems.exists())
            assertEquals(0, rowCount("new_items"))
        }

        val retry = migration {
            assertTrue(ensureSchema(NewItems).isEmpty())
            TransactionManager.current().exec("INSERT INTO new_items VALUES (7)")
        }
        runner.runMigrations(listOf(retry))
        assertEquals(MigrationState.APPLIED, runner.status(listOf(retry)).migrations.single().state)
        transaction(database.database) { assertEquals(1, rowCount("new_items")) }
    }

    @Test
    fun `nontransactional migration creates schema on the runner database and records success`() {
        h2Factory().use { other ->
            val migration = migration(transactional = false) {
                assertNull(TransactionManager.currentOrNull())
                assertTrue(ensureSchema(NewItems).any { it.startsWith("CREATE TABLE") })
                assertNull(TransactionManager.currentOrNull())
            }

            runner.runMigrations(listOf(migration))

            transaction(other.database) { assertFalse(NewItems.exists()) }
            transaction(database.database) { assertTrue(NewItems.exists()) }
            assertEquals(MigrationState.APPLIED, runner.status(listOf(migration)).migrations.single().state)
        }
        assertFailsWith<IllegalStateException> { migration { ensureSchema(NewItems) }.up() }
    }

    @Test
    fun `qualified table creates its schema before its table`() {
        val items = object : Table("svc.items") {
            val id = integer("id").index()

            init {
                check("positive_id") { id greater 0 }
            }
        }
        val migration = migration {
            val statements = ensureSchema(items)
            assertTrue(statements.first().startsWith("CREATE SCHEMA"))
            assertTrue(statements[1].startsWith("CREATE TABLE"))
            assertTrue(statements[1].contains("CHECK"))
            assertEquals(items.indices.single().createStatement(), statements.drop(2))
            assertEquals(false, TransactionManager.current().exec("SELECT id FROM svc.items") { it.next() })
            assertTrue(ensureSchema(items).isEmpty())
        }

        runner.runMigrations(listOf(migration))
        transaction(database.database) {
            exec("INSERT INTO svc.items VALUES (1)")
            assertEquals(1, rowCount("svc.items"))
        }
    }

    @Test
    fun `required column without a default retains the schema policy diagnosis`() {
        transaction(database.database) {
            exec("CREATE TABLE new_items (id INT PRIMARY KEY)")
            exec("INSERT INTO new_items VALUES (7)")
        }
        val items = object : Table("new_items") {
            val id = integer("id")
            val note = varchar("note", 20)
            override val primaryKey = PrimaryKey(id)
        }
        val migration = migration { ensureSchema(items) }

        val failure = assertFailsWith<IllegalStateException> { runner.runMigrations(listOf(migration)) }

        assertTrue(failure.message.orEmpty().startsWith("Schema policy could not add a missing column:"))
        assertTrue(failure.message.orEmpty().contains("A NOT NULL column with no default cannot be added"))
        assertEquals(MigrationState.PENDING, runner.status(listOf(migration)).migrations.single().state)
    }

    @Test
    fun `missing migration database produces an actionable error`() {
        val failure = assertFailsWith<IllegalStateException> {
            migration { ensureSchema(NewItems) }.up()
        }
        assertTrue(failure.message.orEmpty().contains("active Exposed transaction"))
    }

    private fun JdbcTransaction.rowCount(table: String): Int? =
        exec("SELECT COUNT(*) FROM $table") { rs ->
            rs.next()
            rs.getInt(1)
        }

    private fun h2Factory() = DatabaseFactory.create(
        DatabaseConfig(
            url = "jdbc:h2:mem:ensure-schema-${System.nanoTime()}",
            driver = "org.h2.Driver",
            username = "sa",
            password = "",
        ),
    )

    private object NewItems : Table("new_items") {
        val id = integer("id")
        override val primaryKey = PrimaryKey(id)
    }

    private object ItemsWithNote : Table("new_items") {
        val id = integer("id")
        val note = varchar("note", 20).nullable().index()
        override val primaryKey = PrimaryKey(id)
    }
}

private fun migration(transactional: Boolean = true, body: KatalystMigration.() -> Unit): KatalystMigration =
    object : KatalystMigration {
        override val id = "1_ensure_schema"
        override val transactional = transactional
        override fun up() = body()
    }
