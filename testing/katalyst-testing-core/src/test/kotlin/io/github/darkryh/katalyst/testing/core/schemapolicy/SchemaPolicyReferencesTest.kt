package io.github.darkryh.katalyst.testing.core.schemapolicy

import io.github.darkryh.katalyst.config.DatabaseConfig
import io.github.darkryh.katalyst.database.DatabaseFactory
import io.github.darkryh.katalyst.di.config.SchemaManagementBuilder
import io.github.darkryh.katalyst.testing.core.katalystTestEnvironment
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.sql.DriverManager
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Schema policies must prepare, create and validate the same table set, on the right database. */
class SchemaPolicyReferencesTest {
    private val urls = mutableListOf<String>()
    private val open = mutableListOf<DatabaseFactory>()

    @AfterTest
    fun close() = open.forEach { it.close() }

    private fun config(): DatabaseConfig {
        val url = "jdbc:h2:mem:references-${UUID.randomUUID()};DB_CLOSE_DELAY=-1"
        urls += url
        return DatabaseConfig(url, "org.h2.Driver", "sa", "")
    }

    private fun boot(config: DatabaseConfig, configure: SchemaManagementBuilder.() -> Unit) {
        katalystTestEnvironment {
            database(config)
            scan("io.github.darkryh.katalyst.testing.core.schemafixtures.h2unmanagedparent")
            schema(configure)
            disableScheduler()
        }.close()
    }

    private fun message(failure: Throwable) = generateSequence(failure) { it.cause }.mapNotNull { it.message }.joinToString(" | ")

    private fun tableExists(config: DatabaseConfig, name: String): Boolean =
        DriverManager.getConnection(config.url, "sa", "").use { connection ->
            connection.metaData.getTables(null, null, name.uppercase(), null).use { it.next() }
        }

    @Test
    fun `createMissing refuses a child whose referenced table is unmanaged and absent and creates nothing`() {
        // Pins: Exposed expanded the reference graph and silently created the unmarked parent.
        val config = config()

        val failure = assertFails { boot(config) { createMissing() } }

        val text = message(failure)
        assertTrue(text.contains("unmarked_parent", ignoreCase = true) && text.contains("SchemaTable"), text)
        assertFalse(tableExists(config, "unmarked_parent"), "the unmanaged parent must not be created")
        assertFalse(tableExists(config, "child_of_unmarked"))
    }

    @Test
    fun `validation names the missing prerequisite instead of recommending the child alone`() {
        val config = config()

        val failure = assertFails { boot(config) { validateOnStartup() } }

        val text = message(failure)
        assertTrue(text.contains("unresolved table reference"), text)
        assertTrue(text.contains("unmarked_parent", ignoreCase = true), text)
    }

    @Test
    fun `an existing unmanaged parent is only referenced`() {
        val config = config()
        DriverManager.getConnection(config.url, "sa", "").use {
            it.createStatement().execute("CREATE TABLE unmarked_parent (id INT PRIMARY KEY)")
        }

        boot(config) { createMissingAndValidate() }

        assertTrue(tableExists(config, "child_of_unmarked"))
    }

    @Test
    fun `bootstrap schema work runs on its own database while a transaction is open on another`() {
        // Pins: schema work took the ambient transaction instead of the one its block was opened for.
        val other = DatabaseFactory.create(config()).also { open += it }
        val target = config()
        DriverManager.getConnection(target.url, "sa", "").use {
            it.createStatement().execute("CREATE TABLE unmarked_parent (id INT PRIMARY KEY)")
        }

        transaction(other.database) {
            boot(target) { createMissingAndValidate() }
        }

        assertTrue(tableExists(target, "child_of_unmarked"))
        transaction(other.database) {
            assertEquals(0, exec("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME = 'CHILD_OF_UNMARKED'") {
                it.next(); it.getInt(1)
            })
        }
    }
}
