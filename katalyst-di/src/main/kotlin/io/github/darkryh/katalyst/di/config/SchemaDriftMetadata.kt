@file:OptIn(org.jetbrains.exposed.v1.core.InternalApi::class)

package io.github.darkryh.katalyst.di.config

import io.github.darkryh.katalyst.database.storedIdentifier
import org.jetbrains.exposed.v1.core.CheckConstraint
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.vendors.H2Dialect
import org.jetbrains.exposed.v1.core.vendors.MariaDBDialect
import org.jetbrains.exposed.v1.core.vendors.MysqlDialect
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.core.vendors.PrimaryKeyMetadata
import org.jetbrains.exposed.v1.core.vendors.currentDialect
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.vendors.currentDialectMetadata
import java.sql.Connection
import java.sql.DatabaseMetaData
import java.sql.ResultSet

internal data class DatabaseObjectName(val schema: String?, val name: String) {
    fun child(name: String): DatabaseObjectName = DatabaseObjectName(schema, name)
}

internal data class LiveSequence(
    val name: DatabaseObjectName,
    val owner: DatabaseObjectName? = null,
    val column: String? = null,
)

internal data class LiveIndex(
    val name: String,
    val columns: List<String>,
    val unique: Boolean,
    val partial: Boolean,
    val functional: Boolean,
    val type: String? = null,
    val constraint: String? = null,
    val predicate: String? = null,
    val expressions: String? = null,
)

internal data class LiveForeignKey(
    val name: String,
    val target: DatabaseObjectName,
    val columns: List<String>,
    val targetColumns: List<String>,
    val updateRule: ReferenceOption?,
    val deleteRule: ReferenceOption?,
)

internal data class PostgresCheck(val name: String, val definition: String, val validated: Boolean)

internal class SchemaDriftMetadata(
    private val transaction: JdbcTransaction,
    tables: List<Table>,
) {
    private val jdbc = transaction.connection.connection as Connection
    private val dialect = currentDialect
    private val identifiers = transaction.db.identifierManager
    private val mysql = dialect is MysqlDialect
    private val defaultSchema = if (mysql) jdbc.catalog else jdbc.schema
    private val schemas = tables.mapNotNull { nameOf(it).schema }.distinct()
    private val schemaParameters = schemas.joinToString { "?" }

    fun nameOf(table: Table): DatabaseObjectName =
        DatabaseObjectName(table.schemaName?.let(::storedIdentifier) ?: defaultSchema, table.nameInDatabaseCaseUnquoted())

    fun declaredName(name: String): DatabaseObjectName {
        val parts = identifierToken.findAll(name).map { storedIdentifier(it.value) }.toList()
        return DatabaseObjectName(parts.dropLast(1).lastOrNull() ?: defaultSchema, parts.last())
    }

    fun storedIdentifier(name: String): String = transaction.storedIdentifier(name)

    fun sqlName(name: DatabaseObjectName): String =
        listOfNotNull(name.schema, name.name).joinToString(".", transform = ::quoteIdentifier)

    fun quoteIdentifier(name: String): String {
        val quote = identifiers.quoteString
        return if (quote.isBlank()) name else "$quote${name.replace(quote, quote + quote)}$quote"
    }

    fun postgresChecks(relation: String): List<PostgresCheck> = query(
        """
        SELECT conname, pg_catalog.pg_get_constraintdef(oid), convalidated
        FROM pg_catalog.pg_constraint
        WHERE conrelid = pg_catalog.to_regclass(?) AND contype = 'c'
        ORDER BY conname
        """.trimIndent(),
        listOf(relation),
    ) {
        PostgresCheck(getString(1), getString(2).removeSuffix(" NOT VALID").removeSuffix(" NO INHERIT"), getBoolean(3))
    }

    fun postgresIndexDefinitions(relation: String): Map<String, PostgresExpressionProbe.IndexDefinition> = query(
        """
        SELECT idx.relname, pg_catalog.pg_get_expr(i.indpred, i.indrelid), pg_catalog.pg_get_expr(i.indexprs, i.indrelid)
        FROM pg_catalog.pg_index i JOIN pg_catalog.pg_class idx ON idx.oid = i.indexrelid
        WHERE i.indrelid = pg_catalog.to_regclass(?)
        """.trimIndent(),
        listOf(relation),
    ) { getString(1) to PostgresExpressionProbe.IndexDefinition(getString(2), getString(3)) }.toMap()

    fun postgresCheckNames(sqlNames: List<String>): List<String> {
        if (sqlNames.isEmpty()) return emptyList()
        // parse_ident folds unquoted names and unescapes quoted ones; PostgreSQL's name type
        // clips to the server's identifier byte limit without splitting a multibyte character.
        val parameters = sqlNames.joinToString { "?" }
        return query(
            """
            SELECT (pg_catalog.parse_ident(token))[1]::pg_catalog.name::text
            FROM unnest(ARRAY[$parameters]::text[]) WITH ORDINALITY AS names(token, position)
            ORDER BY position
            """.trimIndent(),
            sqlNames,
        ) { getString(1) }
    }

    fun mysqlChecks(tables: List<Table>): Map<Table, List<CheckConstraint>> {
        // MySQL CHECK names are unique per catalog. MariaDB can reuse a name across tables.
        val tableJoin = if (dialect is MariaDBDialect) "AND cc.TABLE_NAME = tc.TABLE_NAME" else ""
        return tables.associateWith { table ->
            val name = nameOf(table)
            val tableSql = transaction.identity(table)
            query(
                """
                SELECT tc.CONSTRAINT_NAME, cc.CHECK_CLAUSE
                FROM INFORMATION_SCHEMA.TABLE_CONSTRAINTS tc
                JOIN INFORMATION_SCHEMA.CHECK_CONSTRAINTS cc ON cc.CONSTRAINT_SCHEMA = tc.CONSTRAINT_SCHEMA
                    AND cc.CONSTRAINT_NAME = tc.CONSTRAINT_NAME $tableJoin
                WHERE tc.CONSTRAINT_TYPE = 'CHECK' AND tc.TABLE_SCHEMA = ? AND tc.TABLE_NAME = ?
                """.trimIndent(),
                listOf(checkNotNull(name.schema), name.name),
            ) { CheckConstraint(tableSql, getString(1), getString(2)) }
        }
    }

    /**
     * Each table's primary key with its columns in key order. JDBC lists primary-key columns by
     * name, so the key position (`KEY_SEQ`) is what tells `(a, b)` from `(b, a)`.
     */
    fun primaryKeys(tables: List<Table>): Map<Table, PrimaryKeyMetadata?> = tables.associateWith { table ->
        val name = nameOf(table)
        val catalog = if (mysql) name.schema else jdbc.catalog
        val schema = if (mysql) null else name.schema
        val rows = jdbc.metaData.getPrimaryKeys(catalog, schema, name.name).use { rows ->
            rows.readRows { Triple(getInt("KEY_SEQ"), getString("COLUMN_NAME"), getString("PK_NAME").orEmpty()) }
        }
        rows.takeIf { it.isNotEmpty() }
            ?.sortedBy { it.first }
            ?.let { ordered -> PrimaryKeyMetadata(ordered.first().third, ordered.map { it.second }) }
    }

    /** The foreign keys of other tables that reference [table], as `constraint on table`. */
    fun referencingKeys(table: Table): List<String> {
        val name = nameOf(table)
        val catalog = if (mysql) name.schema else jdbc.catalog
        val schema = if (mysql) null else name.schema
        return jdbc.metaData.getExportedKeys(catalog, schema, name.name).use { rows ->
            rows.readRows {
                val child = DatabaseObjectName(getString(if (mysql) "FKTABLE_CAT" else "FKTABLE_SCHEM"), getString("FKTABLE_NAME"))
                "${quoteIdentifier(getString("FK_NAME").orEmpty())} on ${sqlName(child)}"
            }
        }.distinct()
    }

    fun foreignKeys(table: Table): List<LiveForeignKey> {
        val name = nameOf(table)
        val catalog = if (mysql) name.schema else jdbc.catalog
        val schema = if (mysql) null else name.schema
        return jdbc.metaData.getImportedKeys(catalog, schema, name.name).use { rows ->
            rows.readRows {
                val target = DatabaseObjectName(getString(if (mysql) "PKTABLE_CAT" else "PKTABLE_SCHEM"), getString("PKTABLE_NAME"))
                val key = LiveForeignKey(
                    getString("FK_NAME").orEmpty(),
                    target,
                    listOf(getString("FKCOLUMN_NAME")),
                    listOf(getString("PKCOLUMN_NAME")),
                    referenceOption(getInt("UPDATE_RULE")),
                    referenceOption(getInt("DELETE_RULE")),
                )
                getInt("KEY_SEQ") to key
            }.groupBy { it.second.name }.values.map { parts ->
                val ordered = parts.sortedBy { it.first }.map { it.second }
                ordered.first().copy(
                    columns = ordered.flatMap { it.columns },
                    targetColumns = ordered.flatMap { it.targetColumns },
                )
            }
        }
    }

    fun sequences(): List<LiveSequence> {
        if (!dialect.supportsCreateSequence) return emptyList()
        return when {
            dialect is PostgreSQLDialect && schemas.isNotEmpty() -> query(
                """
                SELECT ns.nspname, seq.relname, owner_ns.nspname, tbl.relname, col.attname
                FROM pg_catalog.pg_class seq
                JOIN pg_catalog.pg_namespace ns ON ns.oid = seq.relnamespace
                LEFT JOIN pg_catalog.pg_depend d ON d.classid = 'pg_class'::regclass AND d.objid = seq.oid
                    AND d.refclassid = 'pg_class'::regclass AND d.deptype IN ('a', 'i') AND d.refobjsubid > 0
                LEFT JOIN pg_catalog.pg_class tbl ON tbl.oid = d.refobjid
                LEFT JOIN pg_catalog.pg_namespace owner_ns ON owner_ns.oid = tbl.relnamespace
                LEFT JOIN pg_catalog.pg_attribute col ON col.attrelid = tbl.oid AND col.attnum = d.refobjsubid
                WHERE seq.relkind = 'S'
                """.trimIndent(),
                emptyList(),
            ) {
                LiveSequence(
                    DatabaseObjectName(getString(1), getString(2)),
                    getString(4)?.let { DatabaseObjectName(getString(3), it) },
                    getString(5),
                )
            }
            dialect is H2Dialect -> query(
                "SELECT SEQUENCE_SCHEMA, SEQUENCE_NAME FROM INFORMATION_SCHEMA.SEQUENCES",
                emptyList(),
            ) { LiveSequence(DatabaseObjectName(getString(1), getString(2))) }
            else -> currentDialectMetadata.sequences().map { LiveSequence(DatabaseObjectName(defaultSchema, it)) }
        }
    }

    /**
     * The sequence each PostgreSQL column's default draws from, whether or not the sequence is
     * owned by that column. Ownership only decides what is dropped with the column, not what the
     * default calls.
     */
    fun sequenceDefaults(): Map<Pair<DatabaseObjectName, String>, DatabaseObjectName> {
        if (dialect !is PostgreSQLDialect || schemas.isEmpty()) return emptyMap()
        return query(
            """
            SELECT tns.nspname, tbl.relname, att.attname, sns.nspname, seq.relname
            FROM pg_catalog.pg_attrdef d
            JOIN pg_catalog.pg_class tbl ON tbl.oid = d.adrelid
            JOIN pg_catalog.pg_namespace tns ON tns.oid = tbl.relnamespace
            JOIN pg_catalog.pg_attribute att ON att.attrelid = d.adrelid AND att.attnum = d.adnum
            JOIN pg_catalog.pg_depend dep ON dep.classid = 'pg_catalog.pg_attrdef'::regclass AND dep.objid = d.oid
                AND dep.refclassid = 'pg_catalog.pg_class'::regclass AND dep.deptype = 'n'
            JOIN pg_catalog.pg_class seq ON seq.oid = dep.refobjid AND seq.relkind = 'S'
            JOIN pg_catalog.pg_namespace sns ON sns.oid = seq.relnamespace
            WHERE tns.nspname IN ($schemaParameters)
            """.trimIndent(),
            schemas,
        ) {
            (DatabaseObjectName(getString(1), getString(2)) to getString(3)) to DatabaseObjectName(getString(4), getString(5))
        }.toMap()
    }

    fun indexes(tables: List<Table>): Map<Table, List<LiveIndex>> {
        if (tables.isEmpty()) return emptyMap()
        if (dialect is PostgreSQLDialect) {
            // JDBC/Exposed can omit index expressions and index method, and does not identify
            // indexes backed by constraints. PostgreSQL exposes all three on pg_index.
            val indexes = query(
                """
                SELECT ns.nspname, tbl.relname, idx.relname, i.indisunique,
                    i.indpred IS NOT NULL, i.indexprs IS NOT NULL, am.amname, c.conname,
                    pg_catalog.pg_get_expr(i.indpred, i.indrelid), pg_catalog.pg_get_expr(i.indexprs, i.indrelid),
                    ARRAY(SELECT a.attname FROM unnest(i.indkey) WITH ORDINALITY AS k(attnum, pos)
                          JOIN pg_catalog.pg_attribute a ON a.attrelid = tbl.oid AND a.attnum = k.attnum
                          WHERE k.pos <= i.indnkeyatts ORDER BY k.pos)
                FROM pg_catalog.pg_index i
                JOIN pg_catalog.pg_class tbl ON tbl.oid = i.indrelid
                JOIN pg_catalog.pg_namespace ns ON ns.oid = tbl.relnamespace
                JOIN pg_catalog.pg_class idx ON idx.oid = i.indexrelid
                JOIN pg_catalog.pg_am am ON am.oid = idx.relam
                LEFT JOIN pg_catalog.pg_constraint c ON c.conindid = idx.oid AND c.contype IN ('u', 'x')
                WHERE NOT i.indisprimary AND ns.nspname IN ($schemaParameters)
                """.trimIndent(),
                schemas,
            ) {
                val index = LiveIndex(
                    getString(3), (getArray(11).array as Array<*>).map { it as String },
                    getBoolean(4), getBoolean(5), getBoolean(6), getString(7), getString(8),
                    getString(9), getString(10),
                )
                DatabaseObjectName(getString(1), getString(2)) to index
            }.groupBy({ it.first }, { it.second })
            return tables.associateWith { indexes[nameOf(it)].orEmpty() }
        }
        return currentDialectMetadata.existingIndices(*tables.toTypedArray()).mapValues { (_, indexes) ->
            indexes.map {
                LiveIndex(
                    it.indexName, it.columns.map { column -> storedIdentifier(transaction.identity(column)) },
                    it.unique, it.filterCondition != null, !it.functions.isNullOrEmpty(),
                )
            }
        }
    }

    private fun <T> query(sql: String, args: List<String>, read: ResultSet.() -> T): List<T> =
        jdbc.prepareStatement(sql).use { statement ->
            args.forEachIndexed { index, value -> statement.setString(index + 1, value) }
            statement.executeQuery().use { it.readRows(read) }
        }

    private fun <T> ResultSet.readRows(read: ResultSet.() -> T): List<T> = buildList {
        while (next()) add(read())
    }

    private fun referenceOption(rule: Int): ReferenceOption? = when (rule) {
        DatabaseMetaData.importedKeyCascade -> ReferenceOption.CASCADE
        DatabaseMetaData.importedKeySetNull -> ReferenceOption.SET_NULL
        DatabaseMetaData.importedKeyRestrict -> ReferenceOption.RESTRICT
        DatabaseMetaData.importedKeyNoAction -> ReferenceOption.NO_ACTION
        DatabaseMetaData.importedKeySetDefault -> ReferenceOption.SET_DEFAULT
        else -> null
    }

    private companion object {
        val identifierToken = Regex(""""(?:[^"]|"")*"|`(?:[^`]|``)*`|[^.]+""")
    }
}
