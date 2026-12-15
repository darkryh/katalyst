package io.github.darkryh.katalyst.database

import io.github.darkryh.katalyst.config.DatabaseConfig
import org.jetbrains.exposed.v1.core.Table
import io.github.darkryh.katalyst.testing.database.TestDatabase
import io.github.darkryh.katalyst.testing.database.TestDialect
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The PostgreSQL branch of the CREATE_MISSING column pass, which reads live columns from the catalog in one query.
 */
class PostgresColumnPassTest {
    private class Widgets(schema: String, vararg extra: String) : Table("$schema.widgets") {
        val id = long("id")
        val name = varchar("name", 64)
        val extras = extra.map { varchar(it, 32).nullable() }
        override val primaryKey = PrimaryKey(id)
    }

    @Test
    fun `adds only the columns the live table lacks across tables and schemas`() {
        TestDatabase.open(TestDialect.POSTGRES).use { postgres ->
            val schema = postgres.namespace
            val config = DatabaseConfig(postgres.url, postgres.dialect.driver, postgres.user, postgres.password)
            DatabaseFactory.create(config).use { factory ->
                val otherSchema = "${schema}_other"
                val second = object : Table("$otherSchema.gadgets") {
                    val id = long("id")
                    override val primaryKey = PrimaryKey(id)
                }
                try {
                    factory.createSchema(org.jetbrains.exposed.v1.core.Schema(otherSchema))
                    val v1 = Widgets(schema)
                    val other = Widgets(otherSchema, "slug")
                    factory.createTable(v1, second, other)
                    // Nothing missing: the catalog reader must see every live column of both tables.
                    assertEquals(emptyList(), factory.addMissingColumns(v1, second, other))

                    val statements = factory.addMissingColumns(Widgets(schema, "slug"), second, other)
                    assertEquals(1, statements.size, "one added column expected, got $statements")
                    assertTrue(statements.single().contains("slug"))
                    // The column now exists, so a second pass has nothing to add.
                    assertEquals(emptyList(), factory.addMissingColumns(Widgets(schema, "slug"), second, other))
                } finally {
                    postgres.connect().use { connection ->
                        connection.createStatement().use { it.execute("DROP SCHEMA IF EXISTS $otherSchema CASCADE") }
                    }
                }
            }
        }
    }
}
