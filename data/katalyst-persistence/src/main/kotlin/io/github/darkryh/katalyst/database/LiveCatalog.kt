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

/** [visible] means that an unqualified reference would resolve to this target. */
internal class LiveForeignKey(
    val columns: List<String>,
    val targetSchema: String,
    val target: String,
    val targetColumns: List<String>,
    val visible: Boolean,
    val exactTableNames: Boolean,
)

/** What the additive schema pass compares with the model of one table. Names are spelled as the database stores them. */
internal class LiveTable {
    val columns = mutableListOf<String>()
    val indexes = mutableListOf<LiveIndex>()
    val foreignKeys = mutableListOf<LiveForeignKey>()
    val checks = mutableSetOf<String>()
}

private fun JdbcTransaction.postgresNames(tables: Collection<Table>): Map<Table, Pair<String, String>> {
    // The JDBC driver queries the server for each schema read. Its answer already has the stored case.
    val current = (connection.connection as Connection).schema.orEmpty()
    return tables.associateWith { table ->
        val schema = table.schemaName?.let { storedIdentifier(it) } ?: current
        val name = table.schemaName?.let { table.tableName.removePrefix("$it.") } ?: table.tableName
        schema to storedIdentifier(name)
    }
}

/** Exposed asks JDBC for TABLE only. PostgreSQL reports partitioned parents as PARTITIONED TABLE. */
internal fun JdbcTransaction.existingPostgresTables(tables: Collection<Table>): Set<Table> {
    if (tables.isEmpty()) return emptySet()
    val names = postgresNames(tables)
    val jdbc = connection.connection as Connection
    val schemas = jdbc.createArrayOf("text", names.values.map { it.first }.distinct().toTypedArray())
    try {
        val existing = jdbc.prepareStatement(
            "SELECT schemaname, tablename FROM pg_catalog.pg_tables WHERE schemaname = ANY (?)",
        ).use { statement ->
            statement.setArray(1, schemas)
            statement.executeQuery().use { rows ->
                buildSet { while (rows.next()) add(rows.getString(1) to rows.getString(2)) }
            }
        }
        return names.filterValues { it in existing }.keys
    } finally {
        schemas.free()
    }
}

/**
 * The live definition of each of [tables], which must all exist. This runs on every start, so PostgreSQL, MySQL and
 * MariaDB answer for all tables at once: a schema with hundreds of tables costs as many round trips as one with a few.
 * Other databases are read table by table through JDBC.
 */
internal fun JdbcTransaction.liveTables(tables: List<Table>): Map<Table, LiveTable> = when (currentDialect) {
    is PostgreSQLDialect -> {
        val jdbc = connection.connection as Connection
        val names = postgresNames(tables)
        val live = readPostgresTables(jdbc, names.values.mapTo(linkedSetOf()) { it.first })
        names.mapValues { (_, name) -> live[name] ?: LiveTable() }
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
            readMysqlTables(jdbc, schema, current, exact).forEach { (name, table) -> live[key(schema, name)] = table }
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
                ), ns.nspname, pg_catalog.pg_table_is_visible(target.oid),
                ARRAY(
                    SELECT a.attname::text
                    FROM unnest(c.confkey) WITH ORDINALITY k(attnum, position)
                    JOIN pg_catalog.pg_attribute a ON a.attrelid = target.oid AND a.attnum = k.attnum
                    ORDER BY k.position
                )
            FROM pg_catalog.pg_class t
            JOIN pg_catalog.pg_namespace n ON n.oid = t.relnamespace
            JOIN pg_catalog.pg_constraint c ON c.conrelid = t.oid AND c.contype IN ('f', 'c')
            LEFT JOIN pg_catalog.pg_class target ON target.oid = c.confrelid
            LEFT JOIN pg_catalog.pg_namespace ns ON ns.oid = target.relnamespace
            WHERE n.nspname = ANY (?) AND t.relkind IN ('r', 'p')
            """,
        ) {
            if (getString(3) == "c") it.checks += getString(4)
            else it.foreignKeys += LiveForeignKey(strings(6), getString(7), getString(5), strings(9), getBoolean(8), exactTableNames = true)
        }
    } finally {
        array.free()
    }
    return tables
}

/** All tables of one MySQL or MariaDB database, keyed by name. An equality lets MariaDB skip the other databases. */
private fun readMysqlTables(connection: Connection, schema: String, current: String, exact: Boolean): Map<String, LiveTable> {
    val tables = HashMap<String, LiveTable>()
    fun table(name: String) = tables.getOrPut(name) { LiveTable() }
    connection.rows("SELECT TABLE_NAME, COLUMN_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = ? ORDER BY TABLE_NAME, ORDINAL_POSITION", schema) {
        table(getString(1)).columns += getString(2)
    }
    // Neither a prefix nor an expression covers the entire column. Expressions already have a NULL name.
    connection.rows(
        """
        SELECT TABLE_NAME, INDEX_NAME, NON_UNIQUE, CASE WHEN SUB_PART IS NULL THEN COLUMN_NAME END
        FROM information_schema.STATISTICS
        WHERE TABLE_SCHEMA = ?
        ORDER BY TABLE_NAME, INDEX_NAME, SEQ_IN_INDEX
        """,
        schema,
    ) {
        IndexPart(getString(1), getString(2), !getBoolean(3), getString(4))
    }.groupBy { it.table to it.index }.forEach { (key, parts) ->
        val columns = parts.mapNotNull { it.column }
        table(key.first).indexes += LiveIndex(key.second, parts.first().unique, key.second == "PRIMARY", columns.size == parts.size, columns)
    }
    connection.rows(
        """
        SELECT TABLE_NAME, CONSTRAINT_NAME, COLUMN_NAME, REFERENCED_TABLE_SCHEMA, REFERENCED_TABLE_NAME, REFERENCED_COLUMN_NAME
        FROM information_schema.KEY_COLUMN_USAGE
        WHERE TABLE_SCHEMA = ? AND REFERENCED_TABLE_NAME IS NOT NULL
        ORDER BY TABLE_NAME, CONSTRAINT_NAME, ORDINAL_POSITION
        """,
        schema,
    ) {
        ForeignKeyPart(getString(1), getString(2), getString(3), getString(4), getString(5), getString(6))
    }.groupBy { it.table to it.constraint }.forEach { (key, parts) ->
        table(key.first).foreignKeys += parts.foreignKey(current, exact)
    }
    connection.rows("SELECT TABLE_NAME, CONSTRAINT_NAME FROM information_schema.TABLE_CONSTRAINTS WHERE TABLE_SCHEMA = ? AND CONSTRAINT_TYPE = 'CHECK'", schema) {
        table(getString(1)).checks += getString(2)
    }
    return tables
}

private class IndexPart(val table: String, val index: String, val unique: Boolean, val column: String?)

private class ForeignKeyPart(
    val table: String,
    val constraint: String,
    val column: String,
    val targetSchema: String,
    val target: String,
    val targetColumn: String,
)

private fun List<ForeignKeyPart>.foreignKey(current: String, exact: Boolean): LiveForeignKey {
    val first = first()
    return LiveForeignKey(
        map { it.column }, first.targetSchema, first.target, map { it.targetColumn },
        first.targetSchema.equals(current, ignoreCase = !exact), exact,
    )
}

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
        val current = jdbc.schema.orEmpty()
        val schema = table.schemaName?.let { storedIdentifier(it) } ?: current
        jdbc.metaData.getImportedKeys(jdbc.catalog, schema, table.nameInDatabaseCaseUnquoted()).use { rows ->
            buildList {
                while (rows.next()) {
                    add(rows.getInt("KEY_SEQ") to ForeignKeyPart(
                        rows.getString("FKTABLE_NAME"), rows.getString("FK_NAME").orEmpty(), rows.getString("FKCOLUMN_NAME"),
                        rows.getString("PKTABLE_SCHEM").orEmpty(), rows.getString("PKTABLE_NAME"), rows.getString("PKCOLUMN_NAME"),
                    ))
                }
            }
        }.groupBy { it.second.constraint }.values.mapTo(live.foreignKeys) { parts ->
            parts.sortedBy { it.first }.map { it.second }.foreignKey(current, exact = false)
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
