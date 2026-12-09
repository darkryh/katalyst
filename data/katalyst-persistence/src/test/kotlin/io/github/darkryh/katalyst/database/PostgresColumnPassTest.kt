package io.github.darkryh.katalyst.database

import io.github.darkryh.katalyst.config.DatabaseConfig
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The PostgreSQL branch of the CREATE_MISSING column pass, which reads live columns from the catalog in one query.
 * Runs only when `KATALYST_TEST_POSTGRES_URL`, `KATALYST_TEST_POSTGRES_USER` and `KATALYST_TEST_POSTGRES_PASSWORD`
 * name a scratch database; skipped everywhere else.
 */
class PostgresColumnPassTest {
    private val url = System.getenv("KATALYST_TEST_POSTGRES_URL")

    private val schema = "cp_${UUID.randomUUID().toString().replace("-", "").take(10)}"

    private inner class Widgets(vararg extra: String) : Table("$schema.widgets") {
        val id = long("id")
        val name = varchar("name", 64)
        val extras = extra.map { varchar(it, 32).nullable() }
        override val primaryKey = PrimaryKey(id)
    }

    @Test
    fun `adds only the columns the live table lacks across tables and schemas`() {
        assumeTrue(url != null, "no scratch PostgreSQL configured")
        val factory = DatabaseFactory.create(
            DatabaseConfig(
                url = url!!, driver = "org.postgresql.Driver",
                username = System.getenv("KATALYST_TEST_POSTGRES_USER").orEmpty(),
                password = System.getenv("KATALYST_TEST_POSTGRES_PASSWORD").orEmpty(),
            )
        )
        try {
            val second = object : Table("$schema.gadgets") {
                val id = long("id")
                override val primaryKey = PrimaryKey(id)
            }
            val v1 = Widgets()
            factory.createSchema(org.jetbrains.exposed.v1.core.Schema(schema))
            factory.createTable(v1, second)
            // Nothing missing: the catalog reader must see every live column of both tables.
            assertEquals(emptyList(), factory.addMissingColumns(v1, second))

            val statements = factory.addMissingColumns(Widgets("slug"), second)
            assertEquals(1, statements.size, "one added column expected, got $statements")
            assertTrue(statements.single().contains("slug"))
            // The column now exists, so a second pass has nothing to add.
            assertEquals(emptyList(), factory.addMissingColumns(Widgets("slug"), second))
        } finally {
            transaction(factory.database) { exec("DROP SCHEMA IF EXISTS $schema CASCADE") }
            factory.close()
        }
    }
}
