package io.github.darkryh.katalyst.example.migrations

import io.github.darkryh.katalyst.config.DatabaseConfig
import io.github.darkryh.katalyst.database.DatabaseFactory
import io.github.darkryh.katalyst.example.infra.database.tables.AuthAccountsTable
import io.github.darkryh.katalyst.migrations.KatalystMigration
import io.github.darkryh.katalyst.migrations.options.MigrationOptions
import io.github.darkryh.katalyst.migrations.runner.MigrationState
import io.github.darkryh.katalyst.migrations.runner.MigrationRunner
import org.jetbrains.exposed.v1.core.Schema
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class AuthAccountStatusMigrationTest {

    private lateinit var databaseFactory: DatabaseFactory

    @BeforeTest
    fun setUp() {
        databaseFactory = DatabaseFactory.create(
            DatabaseConfig(
                url = "jdbc:h2:mem:auth-status-test-${System.nanoTime()}",
                driver = "org.h2.Driver",
                username = "sa",
                password = ""
            )
        )

        transaction(databaseFactory.database) {
            AuthAccountsTable.schemaName?.let {
                val schemas = Schema(it)
                SchemaUtils.createSchema(schemas)
            }
            SchemaUtils.create(AuthAccountsTable)
        }
    }

    @AfterTest
    fun tearDown() {
        runCatching { databaseFactory.close() }
    }

    @Test
    fun `migration updates dormant accounts and records history`() {
        transaction(databaseFactory.database) {
            AuthAccountsTable.insert { statement ->
                statement[AuthAccountsTable.email] = "dormant@example.com"
                statement[AuthAccountsTable.passwordHash] = "hash"
                statement[AuthAccountsTable.createdAtMillis] = System.currentTimeMillis()
                statement[AuthAccountsTable.lastLoginAtMillis] = null
                statement[AuthAccountsTable.status] = "pending"
            }
            AuthAccountsTable.insert { statement ->
                statement[AuthAccountsTable.email] = "active@example.com"
                statement[AuthAccountsTable.passwordHash] = "hash"
                statement[AuthAccountsTable.createdAtMillis] = System.currentTimeMillis()
                statement[AuthAccountsTable.lastLoginAtMillis] = System.currentTimeMillis()
                statement[AuthAccountsTable.status] = "pending"
            }
        }

        val runner = MigrationRunner(databaseFactory, MigrationOptions())
        val migration = V1NormalizeAuthAccountStatus(databaseFactory)
        runner.runMigrations(listOf(migration))
        val status = runner.status(listOf(migration)).migrations.single()
        assertNotEquals(migration.id, status.checksumCode)
        assertEquals(migration.checksum, status.checksumDb)

        val dormantStatus = transaction(databaseFactory.database) {
            AuthAccountsTable
                .selectAll()
                .andWhere { AuthAccountsTable.email eq "dormant@example.com" }
                .map { it[AuthAccountsTable.status] }
                .single()
        }
        val activeStatus = transaction(databaseFactory.database) {
            AuthAccountsTable
                .selectAll()
                .andWhere { AuthAccountsTable.email eq "active@example.com" }
                .map { it[AuthAccountsTable.status] }
                .single()
        }

        assertEquals("disabled", dormantStatus)
        assertEquals("active", activeStatus)

        val migrationId = V1NormalizeAuthAccountStatus(databaseFactory).id
        val historyCount = transaction(databaseFactory.database) {
            exec(
                "SELECT COUNT(*) FROM katalyst_schema_migrations WHERE migration_id = '$migrationId'"
            ) { rs ->
                if (rs.next()) rs.getLong(1) else 0L
            }
        }

        assertEquals(1L, historyCount)
    }

    @Test
    fun `existing ID-only history remains readable with the content checksum`() {
        val runner = MigrationRunner(databaseFactory, MigrationOptions())
        val migration = V1NormalizeAuthAccountStatus(databaseFactory)
        runner.runMigrations(listOf(object : KatalystMigration {
            override val id = migration.id
            override fun up() = Unit
        }))

        assertTrue(runner.validateMigrations(listOf(migration)).errors.isEmpty())
        runner.runMigrations(listOf(migration))
        val report = runner.status(listOf(migration))
        assertTrue(report.historyReadable)
        val history = report.migrations.single()
        assertEquals(MigrationState.APPLIED, history.state)
        assertEquals(migration.id, history.checksumDb)
        assertEquals(migration.checksum, history.checksumCode)
    }

    @Test
    fun `up is a no-op when the table does not exist`() {
        transaction(databaseFactory.database) {
            SchemaUtils.drop(AuthAccountsTable)
        }

        V1NormalizeAuthAccountStatus(databaseFactory).up()
    }
}
