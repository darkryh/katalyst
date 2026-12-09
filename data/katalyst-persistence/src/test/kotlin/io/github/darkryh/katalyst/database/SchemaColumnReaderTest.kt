package io.github.darkryh.katalyst.database

import java.sql.DriverManager
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals

/** The single-call column reader behind the CREATE_MISSING column pass. */
class SchemaColumnReaderTest {
    private fun connection() =
        DriverManager.getConnection("jdbc:h2:mem:scr_${UUID.randomUUID()};DB_CLOSE_DELAY=-1", "sa", "")

    @Test
    fun `reads every table of one schema in one call`() {
        connection().use { db ->
            db.createStatement().use {
                it.execute("CREATE SCHEMA CHAT_CORE")
                it.execute("CREATE TABLE CHAT_CORE.A (ID BIGINT, NAME VARCHAR(8))")
                it.execute("CREATE TABLE CHAT_CORE.B (ID BIGINT)")
            }
            assertEquals(
                mapOf("A" to listOf("ID", "NAME"), "B" to listOf("ID")),
                readSchemaColumnNames(db, "CHAT_CORE"),
            )
        }
    }

    @Test
    fun `matches the schema literally rather than as a pattern`() {
        connection().use { db ->
            db.createStatement().use {
                it.execute("CREATE SCHEMA CHAT_CORE")
                it.execute("CREATE SCHEMA CHATXCORE")
                it.execute("CREATE TABLE CHAT_CORE.A (ID BIGINT)")
                it.execute("CREATE TABLE CHATXCORE.A (ID BIGINT, EXTRA INT)")
            }
            assertEquals(mapOf("A" to listOf("ID")), readSchemaColumnNames(db, "CHAT_CORE"))
        }
    }

    @Test
    fun `an unknown schema has no tables`() {
        connection().use { db -> assertEquals(emptyMap(), readSchemaColumnNames(db, "NOPE")) }
    }
}
