@file:OptIn(org.jetbrains.exposed.v1.core.InternalApi::class)

package io.github.darkryh.katalyst.di.config

import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.vendors.H2Dialect
import org.jetbrains.exposed.v1.core.vendors.MysqlDialect
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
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
)

internal data class LiveForeignKey(
    val name: String,
    val target: DatabaseObjectName,
    val columns: List<String>,
    val targetColumns: List<String>,
    val updateRule: ReferenceOption?,
    val deleteRule: ReferenceOption?,
)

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

    fun storedIdentifier(name: String): String {
        val quote = identifiers.quoteString
        val folded = identifiers.inProperCase(name)
        return folded.removeSurrounding(quote).replace(quote + quote, quote)
    }

    fun sqlName(name: DatabaseObjectName): String =
        listOfNotNull(name.schema, name.name).joinToString(".", transform = ::quoteIdentifier)

    fun quoteIdentifier(name: String): String {
        val quote = identifiers.quoteString
        return if (quote.isBlank()) name else "$quote${name.replace(quote, quote + quote)}$quote"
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

    fun indexes(tables: List<Table>): Map<Table, List<LiveIndex>> {
        if (tables.isEmpty()) return emptyMap()
        if (dialect is PostgreSQLDialect) {
            // JDBC/Exposed can omit index expressions and index method, and does not identify
            // indexes backed by constraints. PostgreSQL exposes all three on pg_index.
            val indexes = query(
                """
                SELECT ns.nspname, tbl.relname, idx.relname, i.indisunique,
                    i.indpred IS NOT NULL, i.indexprs IS NOT NULL, am.amname, c.conname,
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
                    getString(3), (getArray(9).array as Array<*>).map { it as String },
                    getBoolean(4), getBoolean(5), getBoolean(6), getString(7), getString(8),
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
