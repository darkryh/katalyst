package io.github.darkryh.katalyst.migrations

import io.github.darkryh.katalyst.config.DatabaseConfig
import io.github.darkryh.katalyst.database.DatabaseFactory
import io.github.darkryh.katalyst.migrations.options.MigrationOptions
import io.github.darkryh.katalyst.migrations.runner.MigrationRunner
import io.github.darkryh.katalyst.migrations.runner.MigrationState
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.jdbc.exists
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.testcontainers.DockerClientFactory
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EnsureSchemaPostgresTest {
    @BeforeAll
    fun requireDocker() {
        assumeTrue(
            runCatching { DockerClientFactory.instance().isDockerAvailable }.getOrDefault(false),
            "Docker not available — skipping PostgreSQL schema migration test",
        )
    }

    @Test
    fun `PostgreSQL rolls back schema and backfill and leaves the failed migration pending`() {
        val image = DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres")
        PostgreSQLContainer(image).use { postgres ->
            postgres.start()
            DatabaseFactory.create(
                DatabaseConfig(
                    url = postgres.jdbcUrl,
                    driver = postgres.driverClassName,
                    username = postgres.username,
                    password = postgres.password,
                ),
            ).use { database ->
                transaction(database.database) { exec("CREATE TABLE old_items (id INT)") }
                val migration = object : KatalystMigration {
                    override val id = "1_rollback_schema"
                    override fun up() {
                        val tx = TransactionManager.current()
                        tx.exec("INSERT INTO old_items VALUES (7)")
                        assertTrue(ensureSchema(NewItems).any { it.startsWith("CREATE TABLE") })
                        assertTrue(NewItems.exists())
                        assertTrue(ensureSchema(NewItems).isEmpty())
                        tx.exec("INSERT INTO svc.new_items SELECT id FROM old_items")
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
                    assertFalse(NewItems.exists())
                    assertEquals(false, exec("SELECT id FROM old_items") { it.next() })
                    assertEquals(
                        false,
                        exec("SELECT 1 FROM information_schema.schemata WHERE schema_name = 'svc'") { it.next() },
                    )
                }
            }
        }
    }

    private object NewItems : Table("svc.new_items") {
        val id = integer("id")
    }
}
