package io.github.darkryh.katalyst.migrations

import io.github.darkryh.katalyst.config.DatabaseConfig
import io.github.darkryh.katalyst.database.DatabaseFactory
import io.github.darkryh.katalyst.migrations.options.MigrationOptions
import io.github.darkryh.katalyst.migrations.runner.MigrationRunner
import io.github.darkryh.katalyst.migrations.runner.MigrationState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.jdbc.exists
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `ensureSchema` must act on the database of the runner that started the migration, on every thread. */
class EnsureSchemaDatabaseBindingTest {
    private val outer = h2Factory("outer")
    private val inner = h2Factory("inner")

    @AfterTest
    fun closeDatabases() {
        outer.close()
        inner.close()
    }

    @Test
    fun `a transactional runner nested in a non-transactional migration of another database creates the schema on its own database`() {
        // Pins: the inner runner's ensureSchema opened and committed on the OUTER database.
        val innerMigration = migration("2_inner", transactional = true) {
            assertTrue(ensureSchema(Nested).any { it.startsWith("CREATE TABLE") })
        }
        val outerMigration = migration("1_outer", transactional = false) {
            MigrationRunner(inner, MigrationOptions()).runMigrations(listOf(innerMigration))
        }

        MigrationRunner(outer, MigrationOptions()).runMigrations(listOf(outerMigration))

        transaction(inner.database) { assertTrue(Nested.exists(), "the table belongs on the inner database") }
        transaction(outer.database) { assertFalse(Nested.exists(), "the outer database must stay untouched") }
        assertEquals(MigrationState.APPLIED, MigrationRunner(inner, MigrationOptions()).status(listOf(innerMigration)).migrations.single().state)
    }

    @Test
    fun `the binding is restored for the outer migration after a nested runner finishes`() {
        val innerMigration = migration("2_inner", transactional = true) { ensureSchema(Nested) }
        val outerMigration = migration("1_outer", transactional = false) {
            MigrationRunner(inner, MigrationOptions()).runMigrations(listOf(innerMigration))
            ensureSchema(Outer)
        }

        MigrationRunner(outer, MigrationOptions()).runMigrations(listOf(outerMigration))

        transaction(outer.database) { assertTrue(Outer.exists()); assertFalse(Nested.exists()) }
        transaction(inner.database) { assertTrue(Nested.exists()); assertFalse(Outer.exists()) }
    }

    @Test
    fun `a migration context captured before a dispatcher hop creates the schema on the runner database`() {
        // Pins: a non-transactional ensureSchema on another thread had no database and threw.
        val migration = migration("1_hop", transactional = false) {
            val context = migrationContext()
            val statements = runBlocking { withContext(Dispatchers.IO) { context.ensureSchema(Outer) } }
            assertTrue(statements.any { it.startsWith("CREATE TABLE") })
        }

        MigrationRunner(outer, MigrationOptions()).runMigrations(listOf(migration))

        transaction(outer.database) { assertTrue(Outer.exists()) }
        transaction(inner.database) { assertFalse(Outer.exists()) }
        assertEquals(MigrationState.APPLIED, MigrationRunner(outer, MigrationOptions()).status(listOf(migration)).migrations.single().state)
    }

    @Test
    fun `a transactional migration can use its context on another thread`() {
        val migration = migration("1_hop", transactional = true) {
            val context = migrationContext()
            runBlocking { withContext(Dispatchers.IO) { context.ensureSchema(Outer) } }
        }

        MigrationRunner(outer, MigrationOptions()).runMigrations(listOf(migration))

        transaction(outer.database) { assertTrue(Outer.exists()) }
    }

    @Test
    fun `ensureSchema on another thread without a context explains how to carry the migration database`() {
        val migration = migration("1_hop", transactional = false) {
            val failure = assertFailsWith<IllegalStateException> {
                runBlocking { withContext(Dispatchers.IO) { ensureSchema(Outer) } }
            }
            assertTrue(failure.message.orEmpty().contains("migrationContext()"), failure.message)
        }

        MigrationRunner(outer, MigrationOptions()).runMigrations(listOf(migration))
    }

    @Test
    fun `a migration context needs a running migration or an active transaction`() {
        val failure = assertFailsWith<IllegalStateException> { migration("1_none", transactional = true) {}.migrationContext() }
        assertTrue(failure.message.orEmpty().contains("migrationContext"), failure.message)
    }

    private fun h2Factory(name: String) = DatabaseFactory.create(
        DatabaseConfig(
            url = "jdbc:h2:mem:binding-$name-${System.nanoTime()}",
            driver = "org.h2.Driver",
            username = "sa",
            password = "",
        ),
    )

    private object Nested : Table("nested_items") {
        val id = integer("id")
        override val primaryKey = PrimaryKey(id)
    }

    private object Outer : Table("outer_items") {
        val id = integer("id")
        override val primaryKey = PrimaryKey(id)
    }

    private fun migration(id: String, transactional: Boolean, body: KatalystMigration.() -> Unit): KatalystMigration =
        object : KatalystMigration {
            override val id = id
            override val transactional = transactional
            override fun up() = body()
        }
}
