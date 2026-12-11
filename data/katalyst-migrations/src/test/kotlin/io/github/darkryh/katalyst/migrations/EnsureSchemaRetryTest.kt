package io.github.darkryh.katalyst.migrations

import io.github.darkryh.katalyst.config.DatabaseConfig
import io.github.darkryh.katalyst.database.DatabaseFactory
import io.github.darkryh.katalyst.migrations.options.MigrationOptions
import io.github.darkryh.katalyst.migrations.runner.MigrationRunner
import io.github.darkryh.katalyst.migrations.runner.MigrationState
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class EnsureSchemaRetryTest {
    private val database = DatabaseFactory.create(
        DatabaseConfig("jdbc:h2:mem:ensure-retry-${System.nanoTime()}", "org.h2.Driver", "sa", ""),
    )
    private val runner = MigrationRunner(database, MigrationOptions())

    @AfterTest
    fun close() = database.close()

    private object Coded : Table("retry_items") {
        val id = integer("id")
        val code = integer("code").default(0).uniqueIndex("retry_items_code_unique")
        override val primaryKey = PrimaryKey(id)
    }

    private val migration = object : KatalystMigration {
        override val id = "1_add_code"
        override fun up() {
            ensureSchema(Coded)
        }
    }

    @Test
    fun `ensureSchema retry adds a unique constraint left out by a failed run instead of recording success`() {
        // Pins: H2 commits ADD COLUMN implicitly; the retry then saw the column, skipped the
        // unique constraint and the runner recorded success for a half-applied migration.
        transaction(database.database) {
            exec("CREATE TABLE retry_items (id INT PRIMARY KEY)")
            exec("INSERT INTO retry_items VALUES (1)")
            exec("INSERT INTO retry_items VALUES (2)")
        }

        assertFailsWith<Exception> { runner.runMigrations(listOf(migration)) }
        assertFailsWith<Exception> { runner.runMigrations(listOf(migration)) }
        assertEquals(MigrationState.PENDING, runner.status(listOf(migration)).migrations.single().state)

        transaction(database.database) { exec("UPDATE retry_items SET code = id") }
        runner.runMigrations(listOf(migration))

        assertEquals(MigrationState.APPLIED, runner.status(listOf(migration)).migrations.single().state)
        assertFailsWith<Exception> {
            transaction(database.database) { exec("INSERT INTO retry_items (id, code) VALUES (3, 1)") }
        }
    }
}
