package io.github.darkryh.katalyst.testing.core.schemapolicy

import ch.qos.logback.classic.Level
import io.github.darkryh.katalyst.config.DatabaseConfig
import io.github.darkryh.katalyst.di.aot.BootstrapInventory
import io.github.darkryh.katalyst.di.config.SchemaManagementBuilder
import io.github.darkryh.katalyst.migrations.feature.MigrationFeature
import io.github.darkryh.katalyst.migrations.options.MigrationOptions
import io.github.darkryh.katalyst.testing.core.katalystTestEnvironment
import io.github.darkryh.katalyst.testing.database.TestDatabase
import io.github.darkryh.katalyst.testing.database.TestDialect
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

class SchemaPolicyMysqlTest : SchemaPolicyMysqlFamilyTest(TestDialect.MYSQL)
class SchemaPolicyMariaDbTest : SchemaPolicyMysqlFamilyTest(TestDialect.MARIADB)

abstract class SchemaPolicyMysqlFamilyTest(private val dialect: TestDialect) {
    private lateinit var database: TestDatabase

    @BeforeTest
    fun setUp() {
        database = TestDatabase.open(dialect)
    }

    @AfterTest
    fun tearDown() {
        if (::database.isInitialized) database.close()
    }

    @Test
    fun `fresh boot creates the model and the second boot executes no DDL`() {
        withLogCapture("Exposed") { events ->
            boot { createMissingAndValidate() }
            assertEquals(1, events.count { it.formattedMessage.startsWith("CREATE TABLE") })
            val firstBoot = events.size
            assertEquals(0, boot { createMissingAndValidate() })
            assertTrue(events.drop(firstBoot).none { ddl(it.formattedMessage) }, events.toString())
        }
        assertEquals(0, read("SELECT COUNT(*) FROM dialect_widgets") { it.getInt(1) })
    }

    @Test
    fun `createMissing adds the new model column once and preserves existing rows`() {
        boot { createMissing() }
        execute("INSERT INTO dialect_widgets (name, stock) VALUES ('original', 1)")
        withLogCapture("Exposed") { events ->
            boot(expanded = true) { createMissing() }
            assertEquals(0, boot(expanded = true) { createMissingAndValidate() })
            val changes = events.map { it.formattedMessage }.filter(::ddl)
            assertEquals(1, changes.size, changes.toString())
            assertTrue(changes.single().startsWith("ALTER TABLE dialect_widgets ADD"), changes.toString())
        }
        assertEquals("original", read("SELECT name FROM dialect_widgets WHERE note IS NULL") { it.getString(1) })
    }

    @Test
    fun `changed type is reported with executable MODIFY COLUMN SQL`() {
        boot { createMissing() }
        execute("ALTER TABLE dialect_widgets MODIFY COLUMN name INT NOT NULL")
        val failure = driftFailure { validateOnStartup() }
        assertTrue(failure.contains("0 missing, 1 changed"), failure)
        val sql = failure.lines().drop(1).single().substringAfter("] ")
        assertTrue(Regex("ALTER TABLE dialect_widgets MODIFY COLUMN `?name`? VARCHAR\\(64\\) NOT NULL", RegexOption.IGNORE_CASE)
            .matches(sql), sql)
        execute(sql)
        assertEquals(0, boot { validateOnStartup() })
    }

    @Test
    fun `column and index extras are informational and are retained`() {
        boot { createMissing() }
        execute(
            "ALTER TABLE dialect_widgets ADD COLUMN legacy INT",
            "CREATE INDEX ix_dialect_legacy ON dialect_widgets (legacy)",
        )
        withLogCapture(driftLogger) { events ->
            assertEquals(0, boot { createMissingAndValidate() })
            assertTrue(events.single { it.level == Level.INFO }.formattedMessage.startsWith("2 database object(s)"))
            val names = events.single { it.level == Level.DEBUG }.formattedMessage
            assertTrue("legacy" in names && "ix_dialect_legacy" in names, names)
        }
        assertEquals(0, read("SELECT COUNT(legacy) FROM dialect_widgets") { it.getInt(1) })
        assertEquals("ix_dialect_legacy", read("SHOW INDEX FROM dialect_widgets WHERE Key_name = 'ix_dialect_legacy'") {
            it.getString("Key_name")
        })
    }

    @Test
    fun `migration ensureSchema adds a column and backfills before startup validation`() {
        boot { createMissing() }
        execute("INSERT INTO dialect_widgets (name, stock) VALUES ('original', 1)")
        boot(expanded = true, migrate = true) { validateOnStartup() }
        assertEquals("backfilled", read("SELECT note FROM dialect_widgets") { it.getString(1) })
    }

    @Test
    fun `CHECK metadata compares names and keeps changed expressions outside drift`() {
        boot { createMissing() }
        val drop = if (dialect == TestDialect.MYSQL) "DROP CHECK" else "DROP CONSTRAINT"
        execute(
            "ALTER TABLE dialect_widgets $drop nonzero_stock",
            "ALTER TABLE dialect_widgets ADD CONSTRAINT nonzero_stock CHECK (stock > 1)",
        )
        assertEquals(0, boot { validateOnStartup() })

        execute("ALTER TABLE dialect_widgets $drop nonzero_stock")
        val failure = driftFailure { validateOnStartup() }
        assertTrue(failure.contains("1 missing, 0 changed"), failure)
        val sql = failure.lines().drop(1).single().substringAfter("] ")
        assertTrue(sql.contains("ADD CONSTRAINT nonzero_stock CHECK"), sql)
        execute(sql)
        boot { validateOnStartup() }
    }

    @Test
    fun `CHECK metadata stays within the exact catalog and ignores generated JSON checks`() {
        boot { createMissing() }
        execute("ALTER TABLE dialect_widgets ADD COLUMN payload JSON")
        // The shadow catalog matches the test catalog if a metadata query uses LIKE.
        val shadow = database.namespace.replace('_', 'x')
        try {
            execute(
                "CREATE DATABASE $shadow",
                "CREATE TABLE $shadow.dialect_widgets (amount INT, CONSTRAINT shadow_only CHECK (amount > 0))",
                "CREATE TABLE $shadow.other (amount INT, CONSTRAINT payload CHECK (amount > 0))",
            )
            if (dialect == TestDialect.MARIADB) {
                execute("CREATE TABLE other (amount INT, CONSTRAINT payload CHECK (amount > 0))")
            }
            withLogCapture(driftLogger) { events ->
                assertEquals(0, boot { validateOnStartup() })
                val info = events.single { it.level == Level.INFO }.formattedMessage
                assertTrue(info.startsWith("1 database object(s)"), info)
                val names = events.single { it.level == Level.DEBUG }.formattedMessage
                assertTrue("column " in names && "payload" in names, names)
                assertTrue("constraint " !in names, names)
            }
        } finally {
            execute("DROP DATABASE IF EXISTS $shadow")
        }
    }

    private fun boot(
        expanded: Boolean = false,
        migrate: Boolean = false,
        configure: SchemaManagementBuilder.() -> Unit,
    ): Int? =
        katalystTestEnvironment {
            database(DatabaseConfig(database.url, dialect.driver, database.user, database.password))
            val fixtures = "io.github.darkryh.katalyst.testing.core.schemafixtures.mysqlfamily"
            scan("$fixtures.${if (expanded) "expanded" else "initial"}")
            if (migrate) {
                scan("$fixtures.migration")
                feature(MigrationFeature(MigrationOptions(runAtStartup = true)))
            }
            disableScheduler()
            schema(configure)
        }.use { BootstrapInventory.schemaDriftStatements() }

    private fun driftFailure(configure: SchemaManagementBuilder.() -> Unit): String {
        val failure = assertFails { boot(configure = configure) }
        return generateSequence(failure) { it.cause }.mapNotNull { it.message }
            .first { it.startsWith("Database schema differs from the model") }
    }

    private fun execute(vararg statements: String) {
        database.connect().use { connection ->
            connection.createStatement().use { statement -> statements.forEach { statement.execute(it) } }
        }
    }

    private fun <T> read(sql: String, read: (java.sql.ResultSet) -> T): T = database.connect().use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery(sql).use { rows ->
                assertTrue(rows.next(), sql)
                read(rows)
            }
        }
    }

    private fun ddl(sql: String) = sql.startsWith("CREATE ") || sql.startsWith("ALTER ") || sql.startsWith("DROP ")
}
