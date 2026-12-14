package io.github.darkryh.katalyst.database

import io.github.darkryh.katalyst.config.DatabaseConfig
import io.github.darkryh.katalyst.testing.database.TestDatabase
import io.github.darkryh.katalyst.testing.database.TestDialect
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AdditiveSchemaH2Test : AdditiveSchemaDialectsTest() {
    @Test
    fun `a foreign key to a namesake in another schema does not cover the model`() {
        execute("CREATE SCHEMA elsewhere", "CREATE TABLE elsewhere.ref_parent (id INT PRIMARY KEY)")
        checkMissingReference("elsewhere.ref_parent(id)")
    }

    override fun open(): Pair<DatabaseConfig, AutoCloseable> =
        DatabaseConfig("jdbc:h2:mem:additive_${UUID.randomUUID()};DB_CLOSE_DELAY=-1", "org.h2.Driver", "sa", "") to AutoCloseable {}
}

class AdditiveSchemaPostgresTest : QuotedIdentifierAdditiveSchemaTest() {
    override fun open() = testDatabase(TestDialect.POSTGRES)

    @Test
    fun `partitioned tables are existing tables for both creation and repair`() {
        execute(
            "CREATE TABLE events_by_day (day_id INT NOT NULL) PARTITION BY RANGE (day_id)",
            "CREATE TABLE events_default PARTITION OF events_by_day DEFAULT",
            "CREATE INDEX old_day_idx ON events_by_day (day_id)",
        )
        val events = object : Table("events_by_day") {
            val day = integer("day_id").index("day_idx")
            val note = text("note").nullable()
        }
        val statements = transaction(factory.database) { ensureAdditiveSchema(arrayOf(events)) }
        assertTrue(statements.size == 1 && "note" in statements.single(), statements.toString())
        assertEquals(emptyList(), transaction(factory.database) { ensureAdditiveSchema(arrayOf(events)) })
        execute("SELECT note FROM events_default WHERE false")
    }

    @Test
    fun `inherited columns and checks count but dropped columns and views do not`() {
        execute(
            "CREATE TABLE base_items (code INT CONSTRAINT positive_code CHECK (code > 0))",
            "CREATE TABLE child_items (removed INT) INHERITS (base_items)",
            "ALTER TABLE child_items DROP COLUMN removed",
            "CREATE VIEW visible_items AS SELECT code FROM child_items",
        )
        val child = object : Table("child_items") {
            val code = integer("code")
            val removed = integer("removed").nullable()
            init { check("positive_code") { code greater 0 } }
        }
        val view = object : Table("visible_items") { val extra = integer("extra").nullable() }
        val statements = factory.addMissingColumns(child, view)
        assertTrue(statements.size == 1 && "removed" in statements.single(), statements.toString())
        assertEquals(emptyList(), factory.addMissingColumns(child, view))
    }

    @Test
    fun `a foreign key to a table of the same name in another schema does not match`() {
        val schema = "other_" + UUID.randomUUID().toString().replace("-", "")
        execute("CREATE SCHEMA $schema")
        try {
            execute("CREATE TABLE $schema.ref_parent (id INT PRIMARY KEY)")
            checkMissingReference("$schema.ref_parent(id)")
        } finally {
            execute("DROP SCHEMA $schema CASCADE")
        }
    }

    @Test
    fun `an up to date table needs no DDL privileges`() {
        execute(
            "CREATE TABLE restricted_items (id INT PRIMARY KEY, amount INT, CONSTRAINT positive_amount CHECK (amount > 0))",
            "CREATE INDEX original_amount ON restricted_items (amount)",
        )
        val table = object : Table("restricted_items") {
            val id = integer("id")
            val amount = integer("amount").index("model_amount")
            init { check("positive_amount") { amount greater 0 } }
        }
        transaction(factory.database) {
            // Use a transaction-local read-only role on the disposable CI server. No users or grants are changed.
            val canSwitch = exec("SELECT rolsuper FROM pg_catalog.pg_roles WHERE rolname = current_user") {
                it.next() && it.getBoolean(1)
            }
            assumeTrue(canSwitch == true, "Requires a test server with permission to switch roles")
            exec("SET LOCAL ROLE pg_read_all_data")
            assertEquals(emptyList(), ensureAdditiveSchema(arrayOf(table)))
        }
    }

    @Test
    fun `quoted table names remain distinct from lowercase names`() {
        execute("""CREATE TABLE "MixedItems" (id INT)""", "CREATE TABLE mixeditems (id INT, note INT)")
        val table = object : Table("\"MixedItems\"") { val note = integer("note").nullable() }
        val statements = factory.addMissingColumns(table)
        assertTrue(statements.size == 1 && "note" in statements.single(), statements.toString())
        assertEquals(emptyList(), factory.addMissingColumns(table))
    }
}

abstract class MysqlCatalogTest : AdditiveSchemaDialectsTest() {
    @Test
    fun `a prefix index does not cover the whole column`() {
        execute("CREATE TABLE labels (label VARCHAR(128), INDEX label_prefix (label(8)))")
        val table = object : Table("labels") { val label = varchar("label", 128).index("full_label") }
        val statements = factory.addMissingColumns(table)
        assertTrue(statements.size == 1 && "full_label" in statements.single(), statements.toString())
        assertEquals(emptyList(), factory.addMissingColumns(table))
    }

    @Test
    fun `table lookup follows the server case mode and ignores views`() {
        val exact = transaction(factory.database) {
            exec("SELECT @@lower_case_table_names") { it.next(); it.getInt(1) == 0 }
        }!!
        execute("CREATE TABLE MixedItems (id INT)", "CREATE VIEW visible_items AS SELECT id FROM MixedItems")
        if (exact) execute("CREATE TABLE mixeditems (id INT, note INT)")
        val table = object : Table("MixedItems") { val note = integer("note").nullable() }
        val view = object : Table("visible_items") { val extra = integer("extra").nullable() }
        val statements = factory.addMissingColumns(table, view)
        assertTrue(statements.size == 1 && "note" in statements.single(), statements.toString())
        assertEquals(emptyList(), factory.addMissingColumns(table, view))
        execute("SELECT note FROM MixedItems WHERE 1 = 0")
    }
}

class AdditiveSchemaMysqlTest : MysqlCatalogTest() {
    override fun open() = testDatabase(TestDialect.MYSQL)
}

class AdditiveSchemaMariaDbTest : MysqlCatalogTest() {
    override fun open() = testDatabase(TestDialect.MARIADB)
}

private fun testDatabase(dialect: TestDialect): Pair<DatabaseConfig, AutoCloseable> {
    val database = TestDatabase.open(dialect)
    return DatabaseConfig(database.url, dialect.driver, database.user, database.password) to database
}

/**
 * What `ensureAdditiveSchema` must decide from the live catalog, on every supported engine. Each
 * test pins one audited bug: retries that skip DDL a failed run left undone, and columns that are
 * matched to the wrong live identifier or table.
 */
/** PostgreSQL, where a quoted identifier keeps its case, so `"Code"` and `code` are different columns. */
abstract class QuotedIdentifierAdditiveSchemaTest : AdditiveSchemaDialectsTest() {
    private object QuotedCode : Table("quoted_codes") {
        val id = integer("id")
        val code = integer("\"Code\"").nullable()
        override val primaryKey = PrimaryKey(id)
    }

    @Test
    fun `a quoted mixed-case column is not satisfied by its lowercase lookalike`() {
        // Pins: column lookups fell back to a case-insensitive comparison.
        execute("CREATE TABLE quoted_codes (id INT PRIMARY KEY, code INT)")

        val statements = factory.addMissingColumns(QuotedCode)

        assertTrue(statements.any { "\"Code\"" in it }, statements.toString())
        transaction(factory.database) { exec("SELECT \"Code\" FROM quoted_codes WHERE 1 = 0") }
    }

    private object Booked : Table("booked_items") {
        val id = integer("id")
        val room = integer("room").uniqueIndex("booked_room")
        val day = integer("day").index("booked_day")
        override val primaryKey = PrimaryKey(id)

        init {
            // Longer than the 63 bytes PostgreSQL keeps, with characters of two bytes.
            check("booked_" + "é".repeat(40)) { room greater 0 }
        }
    }

    @Test
    fun `only an index over the same whole rows and key columns stands in for a missing one`() {
        val table = "CREATE TABLE booked_items (id INT PRIMARY KEY, room INT NOT NULL, day INT NOT NULL)"
        fun added(vararg indexes: String): List<String> {
            execute("DROP TABLE IF EXISTS booked_items", table, *indexes)
            return transaction(factory.database) { ensureAdditiveSchema(arrayOf(Booked)) }.also {
                assertEquals(emptyList(), transaction(factory.database) { ensureAdditiveSchema(arrayOf(Booked)) })
            }.filter { "booked_room" in it || "booked_day" in it }
        }

        assertEquals(emptyList(), added("CREATE UNIQUE INDEX a ON booked_items (room) INCLUDE (day)", "CREATE INDEX b ON booked_items (day)"))
        assertEquals(2, added("CREATE UNIQUE INDEX a ON booked_items (room) WHERE day > 0", "CREATE INDEX b ON booked_items ((day + 1))").size)
        assertEquals(2, added("CREATE INDEX a ON booked_items (room)", "CREATE INDEX b ON booked_items (day, room)").size)
    }
}

abstract class AdditiveSchemaDialectsTest {
    protected abstract fun open(): Pair<DatabaseConfig, AutoCloseable>

    protected lateinit var factory: DatabaseFactory
    private lateinit var resource: AutoCloseable

    @BeforeTest
    fun setUp() {
        val (config, closeable) = open()
        resource = closeable
        factory = DatabaseFactory.create(config)
    }

    @AfterTest
    fun tearDown() {
        if (::factory.isInitialized) factory.close()
        if (::resource.isInitialized) resource.close()
    }

    private object Coded : Table("coded_items") {
        val id = integer("id")
        val code = integer("code").default(0).uniqueIndex("coded_items_code_unique")
        val tag = integer("tag").default(0).index("coded_items_tag_idx")
        override val primaryKey = PrimaryKey(id)
    }

    @Test
    fun `ensureSchema retry adds a unique constraint and index left out by a failed run`() {
        // Pins: the retry only built indexes over columns it added itself, so once a failed run
        // had committed the column, the unique constraint was skipped for good.
        execute("CREATE TABLE coded_items (id INT PRIMARY KEY, code INT DEFAULT 0, tag INT DEFAULT 0)")
        execute("INSERT INTO coded_items (id) VALUES (1)", "INSERT INTO coded_items (id) VALUES (2)")

        val duplicates = runCatching { transaction(factory.database) { ensureAdditiveSchema(arrayOf(Coded)) } }
        assertTrue(duplicates.isFailure, "two rows with code 0 cannot get a unique constraint")
        execute("UPDATE coded_items SET code = id")

        val retry = transaction(factory.database) { ensureAdditiveSchema(arrayOf(Coded)) }
        assertTrue(retry.any { "coded_items_code_unique" in it }, retry.toString())
        assertTrue(retry.any { "coded_items_tag_idx" in it }, retry.toString())
        assertEquals(emptyList(), transaction(factory.database) { ensureAdditiveSchema(arrayOf(Coded)) })
        val duplicate = runCatching { execute("INSERT INTO coded_items (id, code) VALUES (3, 1)") }
        assertTrue(duplicate.isFailure, "the unique constraint must now exist")
    }

    private object TenantWidgets : Table("tenant_widgets") {
        val id = integer("id")
        val slug = varchar("slug", 32).nullable()
        override val primaryKey = PrimaryKey(id)
    }

    @Test
    fun `a column is added to a table even when a lookalike table already has that column`() {
        // Pins: the unescaped metadata pattern let tenantXwidgets supply columns for tenant_widgets.
        execute(
            "CREATE TABLE tenant_widgets (id INT PRIMARY KEY)",
            "CREATE TABLE tenantXwidgets (id INT PRIMARY KEY, slug VARCHAR(32))",
        )

        val statements = factory.addMissingColumns(TenantWidgets)

        assertTrue(statements.any { "slug" in it.lowercase() }, statements.toString())
        transaction(factory.database) { exec("SELECT slug FROM tenant_widgets WHERE 1 = 0") }
    }

    private object Parent : Table("ref_parent") {
        val id = integer("id")
        override val primaryKey = PrimaryKey(id)
    }

    private object Child : Table("ref_child") {
        val id = integer("id")
        val parent = reference("parent_id", Parent.id)
        override val primaryKey = PrimaryKey(id)
    }

    @Test
    fun `a child whose referenced table is outside the managed set and absent fails without creating either table`() {
        // Pins: Exposed created the referenced parent on its own, or failed halfway on a missing schema.
        val failure = runCatching { transaction(factory.database) { ensureAdditiveSchema(arrayOf(Child)) } }.exceptionOrNull()

        assertTrue(failure is IllegalStateException, failure.toString())
        assertTrue(failure.message.orEmpty().contains("ref_parent", ignoreCase = true) && failure.message.orEmpty().contains("not managed"), failure.message)
        assertEquals(
            0,
            transaction(factory.database) { exec("SELECT COUNT(*) FROM information_schema.tables WHERE LOWER(table_name) IN ('ref_parent', 'ref_child')") { it.next(); it.getInt(1) } },
        )
    }

    @Test
    fun `a managed parent is created before its child and an existing unmanaged parent is left alone`() {
        transaction(factory.database) { ensureAdditiveSchema(arrayOf(Child, Parent)) }
        assertEquals(emptyList(), transaction(factory.database) { ensureAdditiveSchema(arrayOf(Child)) })

        execute("DROP TABLE ref_child", "DROP TABLE ref_parent", "CREATE TABLE ref_parent (id INT PRIMARY KEY)")
        val statements = transaction(factory.database) { ensureAdditiveSchema(arrayOf(Child)) }
        // Pins: the dropped child was still listed in a catalog cache from an earlier transaction, so it was never recreated.
        val creates = Regex("""^CREATE TABLE (IF NOT EXISTS )?\W?(\w+)""", RegexOption.IGNORE_CASE)
        val created = statements.mapNotNull { creates.find(it)?.groupValues?.get(2)?.lowercase() }
        assertEquals(listOf("ref_child"), created, statements.toString())
    }

    @Test
    fun `a foreign key to a different unique column does not cover the model`() {
        checkMissingReference("ref_parent(other_id)")
    }

    protected fun checkMissingReference(target: String) {
        execute(
            "CREATE TABLE ref_parent (id INT PRIMARY KEY, other_id INT NOT NULL UNIQUE)",
            "CREATE TABLE ref_child (id INT PRIMARY KEY, parent_id INT NOT NULL, " +
                "CONSTRAINT other_fk FOREIGN KEY (parent_id) REFERENCES $target)",
        )
        val statements = factory.addMissingColumns(Child)
        assertTrue(statements.size == 1 && "FOREIGN KEY" in statements.single().uppercase(), statements.toString())
        assertEquals(emptyList(), factory.addMissingColumns(Child))
    }

    private object Guarded : Table("guarded_items") {
        val id = integer("id")
        val amount = integer("amount").default(1)
        val parent = integer("parent_id").default(0).references(Parent.id)
        override val primaryKey = PrimaryKey(id)

        init {
            check("guarded_amount_positive") { amount greater 0 }
        }
    }

    @Test
    fun `ensureSchema retry adds a foreign key and CHECK constraint left out by a failed run`() {
        // Pins: only indexes were restored on retry, so a constraint the failed run never added stayed missing.
        execute(
            "CREATE TABLE ref_parent (id INT PRIMARY KEY)",
            "INSERT INTO ref_parent VALUES (0)",
            "CREATE TABLE guarded_items (id INT PRIMARY KEY, amount INT DEFAULT 1, parent_id INT DEFAULT 0)",
        )

        val statements = transaction(factory.database) { ensureAdditiveSchema(arrayOf(Guarded)) }

        assertTrue(statements.any { it.contains("FOREIGN KEY", ignoreCase = true) }, statements.toString())
        assertTrue(statements.any { it.contains("guarded_amount_positive", ignoreCase = true) }, statements.toString())
        assertEquals(emptyList(), transaction(factory.database) { ensureAdditiveSchema(arrayOf(Guarded)) })
        assertTrue(runCatching { execute("INSERT INTO guarded_items VALUES (1, 1, 99)") }.isFailure, "orphan row must be rejected")
        assertTrue(runCatching { execute("INSERT INTO guarded_items VALUES (2, 0, 0)") }.isFailure, "CHECK must be enforced")
    }

    private object PairParent : Table("pair_parent") {
        val first = integer("first_id")
        val second = integer("second_id")
        override val primaryKey = PrimaryKey(first, second)
    }

    private object PairChild : Table("pair_child") {
        val id = integer("id")
        val one = integer("one")
        val two = integer("two").index("pair_child_two")
        override val primaryKey = PrimaryKey(id)

        init {
            foreignKey(one, two, target = PairParent.primaryKey)
        }
    }

    @Test
    fun `a composite foreign key and an index with other names are recognised by their columns in order`() {
        fun child(reference: String) = arrayOf(
            "CREATE TABLE pair_child (id INT PRIMARY KEY, one INT NOT NULL, two INT NOT NULL, " +
                "CONSTRAINT other_fk FOREIGN KEY ($reference) REFERENCES pair_parent (first_id, second_id))",
            "CREATE INDEX other_index ON pair_child (two)",
        )
        execute("CREATE TABLE pair_parent (first_id INT NOT NULL, second_id INT NOT NULL, PRIMARY KEY (first_id, second_id))", *child("one, two"))
        assertEquals(emptyList(), transaction(factory.database) { ensureAdditiveSchema(arrayOf(PairChild)) })

        execute("DROP TABLE pair_child", *child("two, one"))
        val statements = transaction(factory.database) { ensureAdditiveSchema(arrayOf(PairChild)) }
        assertTrue(statements.single().contains("FOREIGN KEY", ignoreCase = true), statements.toString())
    }

    protected fun execute(vararg statements: String) = transaction(factory.database) { statements.forEach { exec(it) } }
}
