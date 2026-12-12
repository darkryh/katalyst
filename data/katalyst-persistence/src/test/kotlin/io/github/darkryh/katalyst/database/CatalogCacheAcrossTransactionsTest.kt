package io.github.darkryh.katalyst.database

import io.github.darkryh.katalyst.testing.database.TestDatabase
import io.github.darkryh.katalyst.testing.database.TestDialect
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.exists
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Schema of the referenced table, apart from the managed tables' own default schema. */
private const val REFS = "katalyst_cache_refs"

/**
 * Exposed caches catalog lookups per [Database], bound to the connection of the transaction that
 * filled the cache. Schema work in a later transaction must neither reuse that connection, which
 * is closed once its transaction ends on an unpooled database, nor trust what it saw.
 */
abstract class CatalogCacheAcrossTransactionsTest {
    /** A fresh, unpooled database: each transaction gets its own connection, closed when it ends. */
    protected abstract fun open(): Pair<Database, AutoCloseable>

    /** DDL that creates the [REFS] schema, or the database that stands for it. */
    protected abstract val createRefs: String

    /** DDL that drops the [REFS] schema with everything in it. */
    protected abstract val dropRefs: String

    private object Parent : Table("$REFS.cache_parent") {
        val id = integer("id")
        override val primaryKey = PrimaryKey(id)
    }

    private object LocalParent : Table("cache_local_parent") {
        val id = integer("id")
        override val primaryKey = PrimaryKey(id)
    }

    /** Lives in the default schema and references a table in another one. */
    private object Child : Table("cache_child") {
        val id = integer("id")
        val parent = reference("parent_id", Parent.id)
        override val primaryKey = PrimaryKey(id)
    }

    private object LocalChild : Table("cache_local_child") {
        val id = integer("id")
        val parent = reference("parent_id", LocalParent.id)
        override val primaryKey = PrimaryKey(id)
    }

    private object Other : Table("cache_other") {
        val id = integer("id")
        val note = varchar("note", 32).nullable()
        override val primaryKey = PrimaryKey(id)
    }

    private object Probe : Table("cache_probe") {
        val id = integer("id")
        override val primaryKey = PrimaryKey(id)
    }

    @Test
    fun `ensureSchema runs in successive transactions when the referenced table is in another schema`() = withDatabase { database ->
        // Pins (Telleny, beta09-verify): the second transaction looked up the other schema's tables
        // through the first transaction's connection and failed with "This connection has been closed".
        transaction(database) {
            exec(createRefs)
            exec("CREATE TABLE $REFS.cache_parent (id INT NOT NULL PRIMARY KEY)")
        }

        repeat(2) { transaction(database) { ensureAdditiveSchema(arrayOf(Child)) } }

        transaction(database) { assertTrue(Child.exists()) }
    }

    @Test
    fun `ensureSchema notices a referenced table dropped since an earlier transaction`() = withDatabase { database ->
        // Pins: a table list cached by an earlier transaction answered that a dropped table still existed.
        transaction(database) { exec("CREATE TABLE cache_local_parent (id INT NOT NULL PRIMARY KEY)") }
        transaction(database) { ensureAdditiveSchema(arrayOf(LocalChild)) }
        transaction(database) {
            exec("DROP TABLE cache_local_child")
            exec("DROP TABLE cache_local_parent")
        }

        val failure = assertFailsWith<IllegalStateException> {
            transaction(database) { ensureAdditiveSchema(arrayOf(LocalChild)) }
        }

        assertTrue(failure.message.orEmpty().contains("not managed here and does not exist"), failure.message)
    }

    @Test
    fun `addMissingTableColumns sees a table created since an earlier transaction`() = withDatabase { database ->
        // Pins: a table list cached before the table existed hid it, so its missing column was never added.
        transaction(database) { ensureAdditiveSchema(arrayOf(Probe)) }
        transaction(database) { exec("CREATE TABLE cache_other (id INT NOT NULL PRIMARY KEY)") }

        val statements = transaction(database) { addMissingTableColumns(arrayOf(Other)) }

        assertTrue(statements.any { it.contains("note", ignoreCase = true) }, statements.toString())
    }

    private fun withDatabase(block: (Database) -> Unit) {
        val (database, resource) = open()
        try {
            block(database)
        } finally {
            try {
                transaction(database) {
                    exec("DROP TABLE IF EXISTS cache_child")
                    exec(dropRefs)
                }
            } finally {
                TransactionManager.closeAndUnregister(database)
                resource.close()
            }
        }
    }
}

class H2CatalogCacheAcrossTransactionsTest : CatalogCacheAcrossTransactionsTest() {
    override fun open(): Pair<Database, AutoCloseable> =
        Database.connect("jdbc:h2:mem:cache-${System.nanoTime()};DB_CLOSE_DELAY=-1", "org.h2.Driver", "sa", "") to AutoCloseable {}
    override val createRefs = "CREATE SCHEMA IF NOT EXISTS ${REFS.uppercase()}"
    override val dropRefs = "DROP SCHEMA IF EXISTS ${REFS.uppercase()} CASCADE"
}

class PostgresCatalogCacheAcrossTransactionsTest : CatalogCacheAcrossTransactionsTest() {
    override fun open() = unpooled(TestDialect.POSTGRES)
    override val createRefs = "CREATE SCHEMA IF NOT EXISTS $REFS"
    override val dropRefs = "DROP SCHEMA IF EXISTS $REFS CASCADE"
}

class MySqlCatalogCacheAcrossTransactionsTest : CatalogCacheAcrossTransactionsTest() {
    override fun open() = unpooled(TestDialect.MYSQL)
    override val createRefs = "CREATE DATABASE IF NOT EXISTS $REFS"
    override val dropRefs = "DROP DATABASE IF EXISTS $REFS"
}

class MariaDbCatalogCacheAcrossTransactionsTest : CatalogCacheAcrossTransactionsTest() {
    override fun open() = unpooled(TestDialect.MARIADB)
    override val createRefs = "CREATE DATABASE IF NOT EXISTS $REFS"
    override val dropRefs = "DROP DATABASE IF EXISTS $REFS"
}

private fun unpooled(dialect: TestDialect): Pair<Database, AutoCloseable> {
    val test = TestDatabase.open(dialect)
    return Database.connect(test.url, test.dialect.driver, test.user, test.password) to test
}
