package io.github.darkryh.katalyst.testing.core.schemapolicy

import ch.qos.logback.classic.Level
import io.github.darkryh.katalyst.config.DatabaseConfig
import io.github.darkryh.katalyst.di.aot.BootstrapInventory
import io.github.darkryh.katalyst.di.config.SchemaManagementBuilder
import io.github.darkryh.katalyst.testing.core.katalystTestEnvironment
import io.github.darkryh.katalyst.testing.core.schemafixtures.postgres.checks.checkPolicySchema
import io.github.darkryh.katalyst.testing.core.schemafixtures.postgres.checks.longCheckName
import io.github.darkryh.katalyst.testing.core.schemafixtures.postgres.checks.storedUnicodeCheckName
import io.github.darkryh.katalyst.testing.database.TestDatabase
import io.github.darkryh.katalyst.testing.database.TestDialect
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

class SchemaPolicyPostgresCheckTest {
    private lateinit var postgres: TestDatabase
    private val capacity = "$checkPolicySchema.capacity"
    private val quotedCapacity = """"$checkPolicySchema"."capacity""""

    @BeforeTest
    fun setUp() {
        postgres = TestDatabase.open(TestDialect.POSTGRES)
    }

    @AfterTest
    fun tearDown() {
        if (::postgres.isInitialized) postgres.use { execute("DROP SCHEMA IF EXISTS $checkPolicySchema CASCADE") }
    }

    @Test
    fun `PostgreSQL normalizes IN literals casts BETWEEN and nested boolean expressions`() {
        boot { createMissing() }
        execute(
            "INSERT INTO $capacity VALUES (2, 10, 'O''Reilly', 7, 2, 0)",
            // Present only in a prior Exposed model where the column used a narrower type.
            "ALTER TABLE $capacity ADD CONSTRAINT chk_${checkPolicySchema}_capacity_signed_short_low " +
                "CHECK (low BETWEEN -32768 AND 32767)",
        )
        val checks = checkDefinitions()
        assertTrue(checks.values.any { "ANY" in it && "O''Reilly" in it }, checks.toString())
        assertTrue(checks.values.any { "::text" in it && " AND " in it && " OR " in it }, checks.toString())
        assertTrue(checks.keys.any { "_signed_byte_" in it })
        assertTrue(checks.keys.any { "_unsigned_byte_" in it })

        withLogCapture(driftLogger) { events ->
            assertEquals(0, boot { validateOnStartup() })
            assertTrue(events.isEmpty(), events.map { it.formattedMessage }.toString())
        }
        assertEquals(checks, checkDefinitions())
        postgres.connect().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT category FROM $capacity WHERE low = 2").use {
                    assertTrue(it.next())
                    assertEquals("O'Reilly", it.getString(1))
                }
            }
        }
    }

    @Test
    fun `both policies report the changed expression with executable qualified replacement SQL`() {
        boot { createMissing() }
        execute(
            "ALTER TABLE $capacity DROP CONSTRAINT capacity_order",
            "ALTER TABLE $capacity ADD CONSTRAINT capacity_order CHECK (low < high)",
        )
        val old = checkDefinitions()
        val failure = driftFailure { validateOnStartup() }
        assertEquals(failure, driftFailure { createMissingAndValidate() })
        assertTrue(failure.contains("0 missing, 1 changed"), failure)
        assertEquals(
            listOf(
                """ALTER TABLE $quotedCapacity DROP CONSTRAINT "capacity_order"""",
                """ALTER TABLE $quotedCapacity ADD CONSTRAINT "capacity_order" CHECK (low <= high)""",
            ),
            repairSql(failure),
        )

        withLogCapture(driftLogger) { events ->
            boot { validateOnStartup(failOnPendingStatements = false) }
            assertEquals(failure, events.single { it.level == Level.WARN }.formattedMessage)
        }
        assertEquals(old, checkDefinitions())
        execute(*repairSql(failure).toTypedArray())
        assertEquals(0, boot { validateOnStartup() })
    }

    @Test
    fun `matching NOT VALID check has its own finding and validation SQL`() {
        boot { createMissing() }
        execute(
            "ALTER TABLE $capacity DROP CONSTRAINT capacity_order",
            "ALTER TABLE $capacity ADD CONSTRAINT capacity_order CHECK (low <= high) NOT VALID",
        )
        val failure = driftFailure { validateOnStartup() }
        assertTrue(failure.contains("0 missing, 0 changed object(s), 1 unvalidated CHECK constraint(s)"), failure)
        assertEquals(
            listOf("""ALTER TABLE $quotedCapacity VALIDATE CONSTRAINT "capacity_order""""),
            repairSql(failure),
        )
        execute(*repairSql(failure).toTypedArray())
        assertEquals(0, boot { validateOnStartup() })
    }

    @Test
    fun `truncation preserves whole multibyte characters and uses the stored constraint name for repairs`() {
        boot { createMissing() }
        val ascii = longCheckName.take(63)
        assertTrue(ascii in checkDefinitions())
        assertTrue(storedUnicodeCheckName in checkDefinitions())
        boot { validateOnStartup() }

        execute(
            """ALTER TABLE $capacity DROP CONSTRAINT "$storedUnicodeCheckName"""",
            """ALTER TABLE $capacity ADD CONSTRAINT "$storedUnicodeCheckName" CHECK (low > 2)""",
            """ALTER TABLE $capacity DROP CONSTRAINT "$ascii"""",
        )
        val failure = driftFailure { validateOnStartup() }
        assertTrue(failure.contains("1 missing, 1 changed"), failure)
        assertTrue(repairSql(failure).first().contains("ADD CONSTRAINT \"$ascii\""), failure)
        assertTrue(repairSql(failure).any { it.endsWith("DROP CONSTRAINT \"$storedUnicodeCheckName\"") }, failure)
        execute(*repairSql(failure).toTypedArray())
        assertEquals(0, boot { validateOnStartup() })
    }

    @Test
    fun `an Exposed automatic check still in the model is compared`() {
        boot { createMissing() }
        val auto = checkDefinitions().keys.single { it.endsWith("_signed_byte_byte_value") }
        execute(
            "ALTER TABLE $capacity DROP CONSTRAINT $auto",
            "ALTER TABLE $capacity ADD CONSTRAINT $auto CHECK (byte_value BETWEEN -64 AND 63)",
        )
        val failure = driftFailure { validateOnStartup() }
        assertTrue(failure.contains("0 missing, 1 changed"), failure)
        assertTrue(repairSql(failure).any { it.contains("ADD CONSTRAINT \"$auto\"") }, failure)
    }

    @Test
    fun `a check rejected in the probe warns and the other check is still compared`() {
        execute(
            "CREATE TABLE uncompilable_check (number INT NOT NULL, " +
                "CONSTRAINT invalid_check CHECK (number < 9), CONSTRAINT number_positive CHECK (number > 0))",
        )
        withLogCapture(driftLogger) { events ->
            assertEquals(0, boot("uncompilable") { validateOnStartup() })
            val warning = events.single { it.level == Level.WARN }.formattedMessage
            assertTrue(warning.contains("\"${postgres.namespace}\".\"uncompilable_check\".\"invalid_check\" not compared"), warning)
            assertTrue(warning.contains("missing_column"), warning)
            assertTrue(events.single { it.level == Level.DEBUG }.throwableProxy.message.contains("missing_column"))
        }
        execute(
            "ALTER TABLE uncompilable_check DROP CONSTRAINT number_positive",
            "ALTER TABLE uncompilable_check ADD CONSTRAINT number_positive CHECK (number > 1)",
        )
        val failure = driftFailure("uncompilable") { validateOnStartup() }
        assertTrue(failure.contains("0 missing, 1 changed"), failure)
        assertTrue(repairSql(failure).all { "number_positive" in it }, failure)
    }

    private fun boot(fixtures: String = "checks", configure: SchemaManagementBuilder.() -> Unit): Int? =
        katalystTestEnvironment {
            database(DatabaseConfig(postgres.url, postgres.dialect.driver, postgres.user, postgres.password))
            scan("io.github.darkryh.katalyst.testing.core.schemafixtures.postgres.$fixtures")
            schema(configure)
            disableScheduler()
        }.use { BootstrapInventory.schemaDriftStatements() }

    private fun driftFailure(fixtures: String = "checks", configure: SchemaManagementBuilder.() -> Unit): String {
        val failure = assertFails { boot(fixtures, configure) }
        return generateSequence(failure) { it.cause }.mapNotNull { it.message }
            .first { it.startsWith("Database schema differs from the model") }
    }

    private fun repairSql(message: String) = message.lines().drop(1).map { it.substringAfter("] ") }

    private fun execute(vararg statements: String) {
        postgres.connect().use { connection ->
            connection.createStatement().use { statement -> statements.forEach { statement.execute(it) } }
        }
    }

    private fun checkDefinitions(): Map<String, String> = postgres.connect().use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT conname, pg_get_constraintdef(oid) FROM pg_constraint " +
                    "WHERE conrelid = '$capacity'::regclass AND contype = 'c'",
            ).use { rows -> buildMap { while (rows.next()) put(rows.getString(1), rows.getString(2)) } }
        }
    }
}
