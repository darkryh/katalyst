package io.github.darkryh.katalyst.di.config

import io.github.darkryh.katalyst.testing.database.TestDatabase
import io.github.darkryh.katalyst.testing.database.TestDialect
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SchemaDriftIdentityPostgresTest : SchemaDriftIdentityTest(TestDialect.POSTGRES)
class SchemaDriftIdentityMysqlTest : SchemaDriftIdentityTest(TestDialect.MYSQL)
class SchemaDriftIdentityMariaDbTest : SchemaDriftIdentityTest(TestDialect.MARIADB)

/**
 * Validation must tell tables, columns and keys apart exactly: a lookalike name or a different
 * primary key is drift, never a match.
 */
abstract class SchemaDriftIdentityTest(private val dialect: TestDialect) {
    private lateinit var test: TestDatabase
    private lateinit var database: Database

    @BeforeTest
    fun setUp() {
        test = TestDatabase.open(dialect)
        database = Database.connect(test.url, dialect.driver, test.user, test.password)
    }

    @AfterTest
    fun tearDown() {
        if (::database.isInitialized) TransactionManager.closeAndUnregister(database)
        if (::test.isInitialized) test.close()
    }

    private object TenantWidgets : Table("tenant_widgets") {
        val id = integer("id")
        val slug = varchar("slug", 32).nullable()
        override val primaryKey = PrimaryKey(id)
    }

    @Test
    fun `a column missing from a table is not supplied by a lookalike table`() {
        // Pins: the unescaped metadata pattern let tenantXwidgets answer for tenant_widgets.
        execute(
            "CREATE TABLE tenant_widgets (id INT PRIMARY KEY)",
            "CREATE TABLE tenantXwidgets (id INT PRIMARY KEY, slug VARCHAR(32))",
        )

        val statements = inspect(TenantWidgets).statements

        assertTrue(statements.any { it.contains("ADD") && it.contains("slug") }, statements.toString())
    }

    private object ById : Table("keyed") {
        val id = integer("id")
        val slug = varchar("slug", 32)
        override val primaryKey = PrimaryKey(id)
    }

    @Test
    fun `a primary key on different columns is changed and the printed SQL repairs it`() {
        // Pins: only the existence of a primary key was compared, so PRIMARY KEY (slug) passed for (id).
        execute("CREATE TABLE keyed (id INT NOT NULL, slug VARCHAR(32) NOT NULL, PRIMARY KEY (slug))")

        val drift = inspect(ById)

        assertEquals(1, drift.changed.size, drift.statements.toString())
        execute(*drift.statements.toTypedArray())
        assertTrue(inspect(ById).statements.isEmpty())
        val duplicate = runCatching { execute("INSERT INTO keyed VALUES (1, 'a')", "INSERT INTO keyed VALUES (1, 'b')") }
        assertTrue(duplicate.isFailure, "id must now be the key")
    }

    private object Composite : Table("composite_keyed") {
        val a = integer("a")
        val b = integer("b")
        override val primaryKey = PrimaryKey(a, b)
    }

    @Test
    fun `primary key column order is compared`() {
        execute("CREATE TABLE composite_keyed (a INT NOT NULL, b INT NOT NULL, PRIMARY KEY (b, a))")

        assertEquals(1, inspect(Composite).changed.size)

        execute("DROP TABLE composite_keyed", "CREATE TABLE composite_keyed (a INT NOT NULL, b INT NOT NULL, PRIMARY KEY (a, b))")
        assertTrue(inspect(Composite).statements.isEmpty())
    }

    private fun inspect(vararg tables: Table): SchemaDrift = transaction(database) { inspectSchema(tables) }

    private fun execute(vararg statements: String) {
        transaction(database) { statements.forEach { exec(it) } }
    }
}

class SchemaDriftMysqlPrimaryKeyTest : MysqlFamilyPrimaryKeyTest(TestDialect.MYSQL)
class SchemaDriftMariaDbPrimaryKeyTest : MysqlFamilyPrimaryKeyTest(TestDialect.MARIADB)

/** The primary-key replacement SQL must run on the real MySQL family, including AUTO_INCREMENT keys. */
abstract class MysqlFamilyPrimaryKeyTest(private val dialect: TestDialect) {
    private lateinit var test: TestDatabase
    private lateinit var database: Database

    @BeforeTest
    fun setUp() {
        test = TestDatabase.open(dialect)
        database = Database.connect(test.url, dialect.driver, test.user, test.password)
    }

    @AfterTest
    fun tearDown() {
        if (::database.isInitialized) TransactionManager.closeAndUnregister(database)
        if (::test.isInitialized) test.close()
    }

    private object Orders : Table("pk_orders") {
        val id = integer("id").autoIncrement()
        val region = varchar("region", 8)
        override val primaryKey = PrimaryKey(id, region)
    }

    @Test
    fun `replacing an AUTO_INCREMENT primary key runs as printed and keeps the generator`() {
        execute("CREATE TABLE pk_orders (id INT NOT NULL AUTO_INCREMENT, region VARCHAR(8) NOT NULL, PRIMARY KEY (id))")
        execute("INSERT INTO pk_orders (region) VALUES ('eu')")

        val drift = inspect(Orders)
        assertEquals(1, drift.changed.size, drift.statements.toString())
        assertTrue(drift.statements.single().contains("DROP PRIMARY KEY, ADD PRIMARY KEY"), drift.statements.toString())
        execute(*drift.statements.toTypedArray())

        assertTrue(inspect(Orders).statements.isEmpty())
        execute("INSERT INTO pk_orders (region) VALUES ('us')")
        assertEquals(2, transaction(database) { exec("SELECT MAX(id) FROM pk_orders") { it.next(); it.getInt(1) } })
    }

    private object Referenced : Table("pk_parent") {
        val id = integer("id")
        val slug = varchar("slug", 8)
        override val primaryKey = PrimaryKey(id)
    }

    @Test
    fun `a primary key referenced by foreign keys says so in the report`() {
        execute(
            "CREATE TABLE pk_parent (id INT NOT NULL, slug VARCHAR(8) NOT NULL, PRIMARY KEY (slug))",
            "CREATE TABLE pk_child (slug VARCHAR(8) NOT NULL, CONSTRAINT fk_child_parent FOREIGN KEY (slug) REFERENCES pk_parent (slug))",
        )

        val drift = inspect(Referenced)

        assertEquals(1, drift.advisories.size, drift.advisories.toString())
        assertTrue(drift.advisories.single().contains("fk_child_parent") && drift.advisories.single().contains("pk_child"), drift.advisories.toString())
        val message = assertFailsWith<IllegalStateException> { reportSchemaDrift(drift, failOnPendingStatements = true) }.message.orEmpty()
        assertTrue(message.contains("will fail while"), message)
    }

    private fun inspect(vararg tables: Table): SchemaDrift = transaction(database) { inspectSchema(tables) }

    private fun execute(vararg statements: String) {
        transaction(database) { statements.forEach { exec(it) } }
    }
}
