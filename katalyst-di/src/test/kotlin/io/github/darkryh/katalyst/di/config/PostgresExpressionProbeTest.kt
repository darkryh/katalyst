package io.github.darkryh.katalyst.di.config

import io.github.darkryh.katalyst.testing.database.TestDatabase
import io.github.darkryh.katalyst.testing.database.TestDialect
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PostgresExpressionProbeTest {
    private object Numbers : Table("probe_numbers") {
        val number = integer("number").check("number_positive") { it greater 0 }
    }

    @Test
    fun `probe removes temporary tables and leaves earlier work and the real table intact`() {
        TestDatabase.open(TestDialect.POSTGRES).use { postgres ->
            val database = Database.connect(postgres.url, postgres.dialect.driver, postgres.user, postgres.password)
            transaction(database) {
                exec("CREATE TABLE probe_numbers (number INT NOT NULL, CONSTRAINT number_positive CHECK (number > 0))")
                exec("INSERT INTO probe_numbers VALUES (2)")
                exec("CREATE TEMP TABLE test_control (id INT)")
                exec("INSERT INTO test_control VALUES (7)")
                val initial = probeTableCount()
                repeat(2) {
                    val drift = inspectSchema(arrayOf(Numbers))
                    assertTrue(drift.statements.isEmpty(), drift.statements.toString())
                    assertEquals(initial, probeTableCount())
                    assertEquals(7, exec("SELECT id FROM test_control") { it.next(); it.getInt(1) })
                    assertEquals(2, exec("SELECT number FROM probe_numbers") { it.next(); it.getInt(1) })
                }
                exec("INSERT INTO probe_numbers VALUES (3)")
            }
            transaction(database) {
                assertEquals(5, exec("SELECT SUM(number) FROM probe_numbers") { it.next(); it.getInt(1) })
                assertEquals(0, probeTableCount())
            }
        }
    }

    @Test
    fun `failed temporary table creation is rolled back to the savepoint and drift inspection can continue`() {
        TestDatabase.open(TestDialect.POSTGRES).use { postgres ->
            val database = Database.connect(postgres.url, postgres.dialect.driver, postgres.user, postgres.password)
            transaction(database) {
                exec("CREATE TABLE probe_numbers (number INT NOT NULL, CONSTRAINT number_positive CHECK (number > 1))")
            }
            transaction(database) {
                exec("SET TRANSACTION READ ONLY")
                val drift = inspectSchema(arrayOf(Numbers))
                assertTrue(drift.statements.isEmpty(), drift.statements.toString())
                assertEquals(0, probeTableCount())
                assertEquals(0, exec("SELECT COUNT(*) FROM probe_numbers") { it.next(); it.getInt(1) })
            }
        }
    }

    @Test
    fun `validation can still query the real table when the current user lacks TEMP`() {
        TestDatabase.open(TestDialect.POSTGRES, isolateCatalog = true).use { postgres ->
            val reader = "${postgres.namespace}_reader"
            postgres.connect().use { admin ->
                admin.createStatement().use { statement ->
                    statement.execute("CREATE ROLE $reader LOGIN PASSWORD 'fixture-password'")
                    try {
                        statement.execute("REVOKE TEMP ON DATABASE ${postgres.namespace} FROM PUBLIC")
                        statement.execute("CREATE TABLE probe_numbers (number INT NOT NULL, CONSTRAINT number_positive CHECK (number > 1))")
                        statement.execute("GRANT SELECT ON probe_numbers TO $reader")
                        val database = Database.connect(postgres.url, postgres.dialect.driver, reader, "fixture-password")
                        transaction(database) {
                            assertEquals(false, exec("SELECT has_database_privilege(current_user, current_database(), 'TEMP')") {
                                it.next()
                                it.getBoolean(1)
                            })
                            val drift = inspectSchema(arrayOf(Numbers))
                            assertTrue(drift.statements.isEmpty(), drift.statements.toString())
                            assertEquals(0, probeTableCount())
                            assertEquals(0, exec("SELECT COUNT(*) FROM probe_numbers") { it.next(); it.getInt(1) })
                        }
                    } finally {
                        statement.execute("DROP TABLE IF EXISTS probe_numbers")
                        statement.execute("DROP ROLE IF EXISTS $reader")
                    }
                }
            }
        }
    }

    private object Tickets : Table("probe_tickets") {
        val note = varchar("note", 16).nullable()
        val partial = index("probe_tickets_open_idx", false, note, filterCondition = { note.isNotNull() })
    }

    @Test
    fun `an index definition the probe cannot compare is reported as not compared and validation continues`() {
        TestDatabase.open(TestDialect.POSTGRES, isolateCatalog = true).use { postgres ->
            val reader = "${postgres.namespace}_idx_reader"
            val logger = org.slf4j.LoggerFactory.getLogger(schemaDriftLogger.name) as ch.qos.logback.classic.Logger
            val events = ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>().apply { start() }
            logger.addAppender(events)
            try {
                postgres.connect().use { admin ->
                    admin.createStatement().use { statement ->
                        statement.execute("CREATE ROLE $reader LOGIN PASSWORD 'fixture-password'")
                        try {
                            statement.execute("REVOKE TEMP ON DATABASE ${postgres.namespace} FROM PUBLIC")
                            statement.execute("CREATE TABLE probe_tickets (note VARCHAR(16))")
                            statement.execute("CREATE INDEX probe_tickets_open_idx ON probe_tickets (note) WHERE note IS NULL")
                            statement.execute("GRANT SELECT ON probe_tickets TO $reader")
                            val database = Database.connect(postgres.url, postgres.dialect.driver, reader, "fixture-password")
                            transaction(database) {
                                val drift = inspectSchema(arrayOf(Tickets))
                                assertTrue(drift.statements.isEmpty(), drift.statements.toString())
                            }
                        } finally {
                            statement.execute("DROP TABLE IF EXISTS probe_tickets")
                            statement.execute("DROP ROLE IF EXISTS $reader")
                        }
                    }
                }
            } finally {
                logger.detachAppender(events)
            }
            val warning = events.list.single { it.level == ch.qos.logback.classic.Level.WARN }.formattedMessage
            assertTrue(warning.startsWith("index ") && warning.contains("probe_tickets_open_idx") && warning.contains("not compared"), warning)
        }
    }

    private fun JdbcTransaction.probeTableCount() = exec(
        "SELECT COUNT(*) FROM pg_catalog.pg_class WHERE relnamespace = pg_catalog.pg_my_temp_schema() " +
            "AND relname LIKE 'katalyst_check_%'",
    ) { it.next(); it.getInt(1) }
}
