package io.github.darkryh.katalyst.database

import io.github.darkryh.katalyst.config.DatabaseConfig
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.exists
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Schema work must only run on the transaction that is current for its own database. */
class AdditiveSchemaTransactionGuardTest {
    private val first = h2("first")
    private val second = h2("second")

    @AfterTest
    fun close() {
        first.close()
        second.close()
    }

    private object Items : Table("guard_items") {
        val id = integer("id")
        override val primaryKey = PrimaryKey(id)
    }

    @Test
    fun `ensureAdditiveSchema refuses a finished transaction from another scope and changes nothing`() {
        // Pins: schema DDL ran on whatever transaction object it was handed, current or not.
        val finished: JdbcTransaction = transaction(first.database) { this }

        val failure = assertFailsWith<IllegalStateException> {
            transaction(second.database) { finished.ensureAdditiveSchema(arrayOf(Items)) }
        }

        assertTrue(failure.message.orEmpty().contains("currently active"), failure.message)
        transaction(first.database) { assertFalse(Items.exists()) }
        transaction(second.database) { assertFalse(Items.exists()) }
    }

    @Test
    fun `ensureAdditiveSchema in the transaction current for its database still works under an outer transaction on another database`() {
        transaction(first.database) {
            transaction(second.database) { ensureAdditiveSchema(arrayOf(Items)) }
        }

        transaction(second.database) { assertTrue(Items.exists()) }
        transaction(first.database) { assertFalse(Items.exists()) }
    }

    private fun h2(name: String) = DatabaseFactory.create(
        DatabaseConfig("jdbc:h2:mem:guard-$name-${System.nanoTime()}", "org.h2.Driver", "sa", ""),
    )
}
