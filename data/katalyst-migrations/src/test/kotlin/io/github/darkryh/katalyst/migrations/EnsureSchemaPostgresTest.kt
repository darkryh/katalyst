package io.github.darkryh.katalyst.migrations

import io.github.darkryh.katalyst.config.DatabaseConfig
import io.github.darkryh.katalyst.database.DatabaseFactory
import io.github.darkryh.katalyst.migrations.options.MigrationOptions
import io.github.darkryh.katalyst.migrations.runner.MigrationRunner
import io.github.darkryh.katalyst.migrations.runner.MigrationState
import io.github.darkryh.katalyst.testing.database.TestDatabase
import io.github.darkryh.katalyst.testing.database.TestDialect
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.jdbc.exists
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EnsureSchemaPostgresTest {
    @Test
    fun `PostgreSQL rolls back schema and backfill and leaves the failed migration pending`() {
        TestDatabase.open(TestDialect.POSTGRES).use { postgres ->
            val serviceSchema = "${postgres.namespace}_svc"
            val newItems = object : Table("$serviceSchema.new_items") {
                val id = integer("id")
            }
            try {
                DatabaseFactory.create(
                    DatabaseConfig(
                        url = postgres.url,
                        driver = postgres.dialect.driver,
                        username = postgres.user,
                        password = postgres.password,
                    ),
                ).use { database ->
                    transaction(database.database) { exec("CREATE TABLE old_items (id INT)") }
                    val migration = object : KatalystMigration {
                        override val id = "1_rollback_schema"
                        override fun up() {
                            val tx = TransactionManager.current()
                            tx.exec("INSERT INTO old_items VALUES (7)")
                            assertTrue(ensureSchema(newItems).any { it.startsWith("CREATE TABLE") })
                            assertTrue(newItems.exists())
                            assertTrue(ensureSchema(newItems).isEmpty())
                            tx.exec("INSERT INTO $serviceSchema.new_items SELECT id FROM old_items")
                            error("backfill failed")
                        }
                    }
                    val runner = MigrationRunner(database, MigrationOptions())

                    val failure = assertFailsWith<IllegalStateException> { runner.runMigrations(listOf(migration)) }

                    assertEquals("backfill failed", failure.message)
                    assertEquals(
                        MigrationState.PENDING,
                        runner.status(listOf(migration)).migrations.single().state,
                    )
                    transaction(database.database) {
                        assertFalse(newItems.exists())
                        assertEquals(false, exec("SELECT id FROM old_items") { it.next() })
                        assertEquals(
                            false,
                            exec("SELECT 1 FROM information_schema.schemata WHERE schema_name = '$serviceSchema'") { it.next() },
                        )
                    }
                }
            } finally {
                postgres.connect().use { connection ->
                    connection.createStatement().use { it.execute("DROP SCHEMA IF EXISTS $serviceSchema CASCADE") }
                }
            }
        }
    }

}
