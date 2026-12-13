package io.github.darkryh.katalyst.database

import io.github.darkryh.katalyst.testing.database.TestDatabase
import io.github.darkryh.katalyst.testing.database.TestDialect
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.DatabaseMetaData
import kotlin.test.Test
import kotlin.test.assertEquals

/** An up-to-date schema is checked on every start, so its cost must not grow with the number of tables. */
class SchemaCheckQueriesTest {
    private class Item(number: Int, parent: Item?) : Table("item_$number") {
        val id = integer("id")
        val code = integer("code").uniqueIndex()
        val tag = integer("tag").index()
        val parent = integer("parent_id").apply { parent?.let { references(it.id) } }
        override val primaryKey = PrimaryKey(id)

        init {
            check("item_${number}_positive") { code greater 0 }
        }
    }

    @Test
    fun `PostgreSQL checks any number of tables with the same number of queries`() = sameQueries(TestDialect.POSTGRES)

    @Test
    fun `MySQL checks any number of tables with the same number of queries`() = sameQueries(TestDialect.MYSQL)

    @Test
    fun `MariaDB checks any number of tables with the same number of queries`() = sameQueries(TestDialect.MARIADB)

    private companion object {
        /** PostgreSQL's driver asks the server for the current schema every time. */
        val ROUND_TRIPS = setOf("prepareStatement", "createStatement", "getSchema")
    }

    private fun sameQueries(dialect: TestDialect) = TestDatabase.open(dialect).use { server ->
        var queries = 0
        val database = Database.connect({ counting(server.connect(), Connection::class.java) { queries++ } })
        try {
            val tables = generateSequence(Item(0, null)) { Item(it.tableName.substringAfter('_').toInt() + 1, it) }.take(100).toList()
            transaction(database) { ensureAdditiveSchema(tables.toTypedArray()) }
            fun check(count: Int): Int {
                queries = 0
                val start = System.nanoTime()
                assertEquals(emptyList(), transaction(database) { addMissingTableColumns(tables.take(count).toTypedArray()) })
                println("$dialect $count tables: $queries queries, ${(System.nanoTime() - start) / 1_000_000} ms")
                return queries
            }
            check(100)
            assertEquals(check(5), check(100))
        } finally {
            TransactionManager.closeAndUnregister(database)
        }
    }

    /** Counts statements and catalog lookups. Every one of them is at least one round trip. */
    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> counting(target: T, type: Class<T>, count: () -> Unit): T =
        Proxy.newProxyInstance(type.classLoader, arrayOf(type), InvocationHandler { _, method, args ->
            val result = try {
                method.invoke(target, *args.orEmpty())
            } catch (failure: InvocationTargetException) {
                throw failure.targetException
            }
            if (method.returnType == java.sql.ResultSet::class.java || method.name in ROUND_TRIPS) count()
            if (result is DatabaseMetaData) counting(result, DatabaseMetaData::class.java, count) else result
        }) as T
}
