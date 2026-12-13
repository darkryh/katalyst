package io.github.darkryh.katalyst.database

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.vendors.MysqlDialect
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.core.vendors.SQLiteDialect
import org.jetbrains.exposed.v1.core.vendors.currentDialect
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.vendors.currentDialectMetadata
import java.sql.Connection
import java.sql.ResultSet

/** An index as the database stores it. A [plain] one covers whole columns, with no expression and no filter. */
internal class LiveIndex(val name: String, val unique: Boolean, val primary: Boolean, val plain: Boolean, val columns: List<String>)

internal class LiveForeignKey(val columns: List<String>, val target: String)

/** What the additive schema pass compares with the model of one table. Names are spelled as the database stores them. */
internal class LiveTable {
    val columns = mutableListOf<String>()
    val indexes = mutableListOf<LiveIndex>()
    val foreignKeys = mutableListOf<LiveForeignKey>()
    val checks = mutableSetOf<String>()
}

/**
 * The live definition of each of [tables], which must all exist. This runs on every start, so PostgreSQL, MySQL and
 * MariaDB answer for all tables at once: a schema with hundreds of tables costs as many round trips as one with a few.
 * Other databases are read table by table through JDBC.
 */
internal fun JdbcTransaction.liveTables(tables: List<Table>): Map<Table, LiveTable> = when (currentDialect) {
    is PostgreSQLDialect -> {
        val jdbc = connection.connection as Connection
        // The driver asks the server for the schema on every read.
        val current = jdbc.schema.orEmpty()
        val schemaOf = { table: Table -> db.identifierManager.inProperCase(table.schemaName ?: current) }
        val live = readPostgresTables(jdbc, tables.mapTo(linkedSetOf(), schemaOf))
        tables.associateWith { live[schemaOf(it) to it.nameInDatabaseCaseUnquoted()] ?: LiveTable() }
    }
    is MysqlDialect -> {
        val jdbc = connection.connection as Connection
        val current = jdbc.catalog.orEmpty()
        // 0 compares table and database names exactly. The other modes ignore their case.
        val exact = jdbc.rows("SELECT @@lower_case_table_names") { getInt(1) }.single() == 0
        val key = { schema: String, table: String -> if (exact) schema to table else schema.lowercase() to table.lowercase() }
        val schemaOf = { table: Table -> db.identifierManager.inProperCase(table.schemaName ?: current) }
        val live = HashMap<Pair<String, String>, LiveTable>()
        for (schema in tables.mapTo(linkedSetOf(), schemaOf)) {
            readMysqlTables(jdbc, schema).forEach { (name, table) -> live[key(schema, name)] = table }
        }
        tables.associateWith { live[key(schemaOf(it), it.nameInDatabaseCaseUnquoted())] ?: LiveTable() }
    }
    else -> liveColumns(tables).mapValues { (table, columns) -> readTable(table, columns.map { it.name }) }
}

/** All ordinary and partitioned tables of [schemas], keyed by schema and table name. */
internal fun readPostgresTables(connection: Connection, schemas: Collection<String>): Map<Pair<String, String>, LiveTable> {
    val tables = HashMap<Pair<String, String>, LiveTable>()
    val array = connection.createArrayOf("text", schemas.toTypedArray())
    fun read(sql: String, row: ResultSet.(LiveTable) -> Unit) {
        connection.prepareStatement(sql).use { statement ->
            statement.setArray(1, array)
            statement.executeQuery().use { rows ->
                while (rows.next()) rows.row(tables.getOrPut(rows.getString(1) to rows.getString(2)) { LiveTable() })
            }
        }
    }
    try {
        // A dropped column stays in pg_attribute, but it is not a column.
        read(
            """
            SELECT n.nspname, t.relname, a.attname
            FROM pg_catalog.pg_class t
            JOIN pg_catalog.pg_namespace n ON n.oid = t.relnamespace
            JOIN pg_catalog.pg_attribute a ON a.attrelid = t.oid AND a.attnum > 0 AND NOT a.attisdropped
            WHERE n.nspname = ANY (?) AND t.relkind IN ('r', 'p')
            ORDER BY t.oid, a.attnum
            """,
        ) { it.columns += getString(3) }
        // indoption has one entry for each key column, so it leaves out the columns an index only INCLUDEs.
        read(
            """
            SELECT n.nspname, t.relname, i.relname, x.indisunique, x.indisprimary, x.indexprs IS NULL AND x.indpred IS NULL,
                ARRAY(
                    SELECT a.attname::text
                    FROM unnest(x.indkey) WITH ORDINALITY k(attnum, position)
                    JOIN pg_catalog.pg_attribute a ON a.attrelid = t.oid AND a.attnum = k.attnum
                    WHERE k.position <= array_length(x.indoption, 1)
                    ORDER BY k.position
                )
            FROM pg_catalog.pg_class t
            JOIN pg_catalog.pg_namespace n ON n.oid = t.relnamespace
            JOIN pg_catalog.pg_index x ON x.indrelid = t.oid
            JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid
            WHERE n.nspname = ANY (?) AND t.relkind IN ('r', 'p')
            """,
        ) { it.indexes += LiveIndex(getString(3), getBoolean(4), getBoolean(5), getBoolean(6), strings(7)) }
        read(
            """
            SELECT n.nspname, t.relname, c.contype::text, c.conname, target.relname,
                ARRAY(
                    SELECT a.attname::text
                    FROM unnest(c.conkey) WITH ORDINALITY k(attnum, position)
                    JOIN pg_catalog.pg_attribute a ON a.attrelid = t.oid AND a.attnum = k.attnum
                    ORDER BY k.position
                )
            FROM pg_catalog.pg_class t
            JOIN pg_catalog.pg_namespace n ON n.oid = t.relnamespace
            JOIN pg_catalog.pg_constraint c ON c.conrelid = t.oid AND c.contype IN ('f', 'c')
            LEFT JOIN pg_catalog.pg_class target ON target.oid = c.confrelid
            WHERE n.nspname = ANY (?) AND t.relkind IN ('r', 'p')
            """,
        ) {
            if (getString(3) == "c") it.checks += getString(4) else it.foreignKeys += LiveForeignKey(strings(6), getString(5))
        }
    } finally {
        array.free()
    }
    return tables
}

/** All tables of one MySQL or MariaDB database, keyed by name. An equality lets MariaDB skip the other databases. */
private fun readMysqlTables(connection: Connection, schema: String): Map<String, LiveTable> {
    val tables = HashMap<String, LiveTable>()
    fun table(name: String) = tables.getOrPut(name) { LiveTable() }
    connection.rows("SELECT TABLE_NAME, COLUMN_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = ? ORDER BY TABLE_NAME, ORDINAL_POSITION", schema) {
        table(getString(1)).columns += getString(2)
    }
    // The column of an expression is NULL.
    connection.rows("SELECT TABLE_NAME, INDEX_NAME, NON_UNIQUE, COLUMN_NAME FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = ? ORDER BY TABLE_NAME, INDEX_NAME, SEQ_IN_INDEX", schema) {
        IndexPart(getString(1), getString(2), !getBoolean(3), getString(4))
    }.groupBy { it.table to it.index }.forEach { (key, parts) ->
        val columns = parts.mapNotNull { it.column }
        table(key.first).indexes += LiveIndex(key.second, parts.first().unique, key.second == "PRIMARY", columns.size == parts.size, columns)
    }
    connection.rows("SELECT TABLE_NAME, CONSTRAINT_NAME, COLUMN_NAME, REFERENCED_TABLE_NAME FROM information_schema.KEY_COLUMN_USAGE WHERE TABLE_SCHEMA = ? AND REFERENCED_TABLE_NAME IS NOT NULL ORDER BY TABLE_NAME, CONSTRAINT_NAME, ORDINAL_POSITION", schema) {
        List(4) { getString(it + 1) }
    }.groupBy { it[0] to it[1] }.forEach { (key, parts) ->
        table(key.first).foreignKeys += LiveForeignKey(parts.map { it[2] }, parts.first()[3])
    }
    connection.rows("SELECT TABLE_NAME, CONSTRAINT_NAME FROM information_schema.TABLE_CONSTRAINTS WHERE TABLE_SCHEMA = ? AND CONSTRAINT_TYPE = 'CHECK'", schema) {
        table(getString(1)).checks += getString(2)
    }
    return tables
}

private class IndexPart(val table: String, val index: String, val unique: Boolean, val column: String?)

/** One table through JDBC and Exposed, for databases without a reader of their own. */
private fun JdbcTransaction.readTable(table: Table, names: List<String>): LiveTable {
    val live = LiveTable()
    live.columns += names
    if (table.indices.isNotEmpty()) {
        currentDialectMetadata.existingIndices(table)[table].orEmpty().mapTo(live.indexes) { index ->
            val plain = index.filterCondition == null && index.functions.isNullOrEmpty()
            LiveIndex(index.indexName, index.unique, false, plain, index.columns.map { storedIdentifier(identity(it)) })
        }
    }
    if (table.foreignKeys.isNotEmpty() && currentDialect !is SQLiteDialect) {
        val jdbc = connection.connection as Connection
        val schema = db.identifierManager.inProperCase(table.schemaName ?: jdbc.schema.orEmpty())
        jdbc.metaData.getImportedKeys(jdbc.catalog, schema, table.nameInDatabaseCaseUnquoted()).use { rows ->
            buildList {
                while (rows.next()) {
                    add(rows.getInt("KEY_SEQ") to listOf(rows.getString("FK_NAME").orEmpty(), rows.getString("FKCOLUMN_NAME"), rows.getString("PKTABLE_NAME")))
                }
            }
        }.groupBy { it.second[0] }.values.mapTo(live.foreignKeys) { parts ->
            LiveForeignKey(parts.sortedBy { it.first }.map { it.second[1] }, parts.first().second[2])
        }
    }
    if (currentDialect.supportsAlterCheckConstraint && table.checkConstraints().isNotEmpty()) {
        currentDialectMetadata.existingCheckConstraints(table)[table].orEmpty().mapTo(live.checks) { it.checkName }
    }
    return live
}

private fun <T> Connection.rows(sql: String, parameter: String? = null, row: ResultSet.() -> T): List<T> =
    prepareStatement(sql).use { statement ->
        if (parameter != null) statement.setString(1, parameter)
        statement.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.row()) } }
    }

private fun ResultSet.strings(column: Int): List<String> = (getArray(column).array as Array<*>).map { it as String }
