package io.github.darkryh.katalyst.di.config

import io.github.darkryh.katalyst.testing.database.TestDatabase
import io.github.darkryh.katalyst.testing.database.TestDialect
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.lowerCase
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** PostgreSQL-only drift: identifiers, index predicates, sequences and prerequisite tables. */
class SchemaDriftPostgresDefinitionsTest {
    private lateinit var test: TestDatabase
    private lateinit var database: Database

    @BeforeTest
    fun setUp() {
        test = TestDatabase.open(TestDialect.POSTGRES)
        database = Database.connect(test.url, test.dialect.driver, test.user, test.password)
    }

    @AfterTest
    fun tearDown() {
        if (::database.isInitialized) TransactionManager.closeAndUnregister(database)
        if (::test.isInitialized) test.close()
    }

    private object QuotedCode : Table("quoted_codes") {
        val id = integer("id")
        val code = integer("\"Code\"").nullable()
        override val primaryKey = PrimaryKey(id)
    }

    @Test
    fun `a quoted mixed-case column is not matched by its lowercase lookalike`() {
        // Pins: validation fell back to a case-insensitive name match and accepted code for "Code".
        execute("CREATE TABLE quoted_codes (id INT PRIMARY KEY, code INT)")

        val statements = inspect(QuotedCode).statements

        assertTrue(statements.any { it.contains("ADD COLUMN \"Code\"") || it.contains("ADD \"Code\"") }, statements.toString())
    }

    private object Tickets : Table("tickets") {
        val id = integer("id")
        val note = varchar("note", 32).nullable()
        val flag = varchar("flag", 8).nullable()
        override val primaryKey = PrimaryKey(id)
        val partial = index("tickets_open_idx", false, note, filterCondition = { note.isNotNull() })
    }

    @Test
    fun `a same-named partial index with the opposite predicate is changed`() {
        // Pins: the catalog query only recorded that a predicate existed, so any predicate matched.
        execute(
            "CREATE TABLE tickets (id INT PRIMARY KEY, note VARCHAR(32), flag VARCHAR(8))",
            "CREATE INDEX tickets_open_idx ON tickets (note) WHERE note IS NULL",
        )

        val drift = inspect(Tickets)

        assertEquals(1, drift.changed.size, drift.statements.toString())
        assertTrue(drift.statements.any { it.contains("DROP INDEX") && it.contains("tickets_open_idx") }, drift.statements.toString())
        execute(*drift.statements.toTypedArray())
        assertTrue(inspect(Tickets).statements.isEmpty())
    }

    @Test
    fun `a partial index with an equivalent predicate that PostgreSQL rewrites is not drift`() {
        execute(
            "CREATE TABLE tickets (id INT PRIMARY KEY, note VARCHAR(32), flag VARCHAR(8))",
            "CREATE INDEX tickets_open_idx ON tickets (note) WHERE ((note IS NOT NULL))",
        )

        assertTrue(inspect(Tickets).statements.isEmpty())
    }

    private object Normalized : Table("normalized") {
        val id = integer("id")
        val name = varchar("name", 32)
        override val primaryKey = PrimaryKey(id)
        val lowered = index("normalized_lower_idx", false, functions = listOf(name.lowerCase()))
    }

    @Test
    fun `an expression index with a different expression is changed`() {
        execute(
            "CREATE TABLE normalized (id INT PRIMARY KEY, name VARCHAR(32) NOT NULL)",
            "CREATE INDEX normalized_lower_idx ON normalized (upper(name))",
        )

        val drift = inspect(Normalized)

        assertEquals(1, drift.changed.size, drift.statements.toString())
        execute("DROP INDEX normalized_lower_idx", "CREATE INDEX normalized_lower_idx ON normalized (lower(name))")
        assertTrue(inspect(Normalized).statements.isEmpty())
    }

    private object Billed : Table("billed") {
        val id = long("id").autoIncrement()
        override val primaryKey = PrimaryKey(id)
    }

    @Test
    fun `a default drawing from an unowned sequence is a working generator`() {
        // Pins: ownership was used to find the sequence, so an unowned custom one was reported missing.
        execute(
            "CREATE SEQUENCE custom_seq",
            "CREATE TABLE billed (id BIGINT PRIMARY KEY DEFAULT nextval('custom_seq'))",
        )

        val drift = inspect(Billed)

        assertTrue(drift.statements.isEmpty(), drift.statements.toString())
        assertTrue(drift.extra.none { it.contains("custom_seq") }, drift.extra.toString())
    }

    @Test
    fun `converting a populated key to a generator continues after the existing keys`() {
        // Pins: the printed fix created a sequence starting at 1 and the next insert collided with id 1.
        execute("CREATE TABLE billed (id BIGINT PRIMARY KEY)", "INSERT INTO billed VALUES (1), (2), (7)")

        val drift = inspect(Billed)

        assertTrue(drift.statements.isNotEmpty())
        execute(*drift.statements.toTypedArray())
        execute("INSERT INTO billed DEFAULT VALUES")
        assertEquals(8L, transaction(database) { exec("SELECT MAX(id) FROM billed") { it.next(); it.getLong(1) } })
        assertTrue(inspect(Billed).statements.isEmpty())
    }

    private object Parent : LongIdTable("parent_items")
    private object Child : LongIdTable("child_items") {
        val parent = reference("parent_id", Parent)
    }

    @Test
    fun `validation reports a referenced table that is neither managed nor present`() {
        // Pins: validation dropped the unselected parent and recommended the child without it.
        val drift = inspect(Child)

        assertEquals(1, drift.unresolvedReferences.size)
        assertTrue(drift.unresolvedReferences.single().contains("parent_items"), drift.unresolvedReferences.toString())
        val message = assertFailsWith<IllegalStateException> { reportSchemaDrift(drift, failOnPendingStatements = true) }.message.orEmpty()
        assertTrue(message.contains("1 unresolved table reference(s)") && message.contains("parent_items"), message)
    }

    @Test
    fun `validation accepts a reference to a managed or an existing table`() {
        execute("CREATE TABLE parent_items (id BIGSERIAL PRIMARY KEY)", "CREATE TABLE child_items (id BIGSERIAL PRIMARY KEY, parent_id BIGINT NOT NULL REFERENCES parent_items(id))")

        assertTrue(inspect(Child).unresolvedReferences.isEmpty())
        assertTrue(inspect(Child, Parent).unresolvedReferences.isEmpty())
    }

    @Test
    fun `validation in a later transaction notices a referenced table dropped since an earlier one`() {
        // Pins: a table list cached by an earlier transaction still reported the dropped parent as present.
        execute("CREATE TABLE parent_items (id BIGSERIAL PRIMARY KEY)")
        assertTrue(inspect(Child).unresolvedReferences.isEmpty())

        execute("DROP TABLE parent_items")

        assertEquals(1, inspect(Child).unresolvedReferences.size)
    }

    private object RemoteParent : LongIdTable("katalyst_drift_refs.remote_parent")
    private object RemoteChild : LongIdTable("remote_child") {
        val parent = reference("parent_id", RemoteParent)
    }

    @Test
    fun `validation runs again in a new transaction when the referenced table is in another schema`() {
        // Pins: the second inspection read the other schema through the first transaction's closed connection.
        try {
            execute("CREATE SCHEMA katalyst_drift_refs", "CREATE TABLE katalyst_drift_refs.remote_parent (id BIGSERIAL PRIMARY KEY)")

            repeat(2) { assertTrue(inspect(RemoteChild).unresolvedReferences.isEmpty()) }
        } finally {
            execute("DROP SCHEMA IF EXISTS katalyst_drift_refs CASCADE")
        }
    }

    private fun inspect(vararg tables: Table): SchemaDrift = transaction(database) { inspectSchema(tables) }

    private fun execute(vararg statements: String) {
        transaction(database) { statements.forEach { exec(it) } }
    }
}
