@file:OptIn(InternalApi::class)

package io.github.darkryh.katalyst.database

import io.github.darkryh.katalyst.core.annotation.KatalystInternalApi
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.statements.api.ExposedMetadataUtils.asColumnMetadata
import org.jetbrains.exposed.v1.core.vendors.ColumnMetadata
import org.jetbrains.exposed.v1.core.vendors.H2Dialect
import org.jetbrains.exposed.v1.core.vendors.MysqlDialect
import org.jetbrains.exposed.v1.core.vendors.OracleDialect
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.core.vendors.currentDialect
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.statements.jdbc.JdbcResult
import org.jetbrains.exposed.v1.jdbc.vendors.currentDialectMetadata
import java.sql.Connection

/**
 * The name the database stores for [name], which may be quoted: unquoted names are folded to the
 * dialect's case and quoted names keep their exact spelling.
 */
@KatalystInternalApi
fun JdbcTransaction.storedIdentifier(name: String): String {
    val quote = db.identifierManager.quoteString
    return db.identifierManager.inProperCase(name).removeSurrounding(quote).replace(quote + quote, quote)
}

/**
 * The live name, among [names], of [column] itself, or null when the table lacks it. On PostgreSQL
 * identifiers match exactly: the quoted `"Code"` is not the lowercase `code`, and application SQL
 * written for one fails on the other. Other engines keep a case-insensitive fallback, because
 * tables created by hand there are commonly folded differently from the model's quoting (H2 folds
 * unquoted names to upper case, MySQL and MariaDB column names ignore case).
 */
@KatalystInternalApi
fun JdbcTransaction.liveColumnName(column: Column<*>, names: Collection<String>): String? {
    val stored = storedIdentifier(identity(column))
    return names.firstOrNull { it == stored }
        ?: names.firstOrNull { currentDialect !is PostgreSQLDialect && it.equals(stored, ignoreCase = true) }
}

/**
 * The live columns of each of [tables], which must all exist. Unlike Exposed's own reader, the
 * schema and table name are matched literally: `_` and `%` in a name are not JDBC wildcards, so a
 * table never receives the columns of a lookalike such as `tenantXwidgets` for `tenant_widgets`.
 */
@KatalystInternalApi
fun JdbcTransaction.liveColumns(tables: List<Table>): Map<Table, List<ColumnMetadata>> {
    // Exposed's reader also enriches Oracle column comments from the Oracle catalog, which the
    // generic JDBC read below does not. Oracle keeps that reader, wildcard matching included.
    if (currentDialect is OracleDialect) return currentDialectMetadata.tableColumns(*tables.toTypedArray())
    val jdbc = connection.connection as Connection
    val metaData = jdbc.metaData
    val escape = metaData.searchStringEscape.orEmpty()
    fun literal(name: String) = if (escape.isEmpty()) name else {
        name.replace(escape, escape + escape).replace("_", escape + "_").replace("%", escape + "%")
    }
    val mysql = currentDialect is MysqlDialect
    val currentSchema = (if (mysql) jdbc.catalog else jdbc.schema).orEmpty()
    return tables.associateWith { table ->
        val schema = db.identifierManager.inProperCase(table.schemaName ?: currentSchema)
        val catalog = if (!mysql || schema == currentSchema) jdbc.catalog else schema
        val types = prefetchedH2Types(jdbc, table)
        metaData.getColumns(catalog, literal(schema), literal(table.nameInDatabaseCaseUnquoted()), "%").use { rows ->
            val result = JdbcResult(rows)
            buildList { while (result.next()) add(result.asColumnMetadata(types)) }
        }
    }
}

// H2 reports its precise type names only through SHOW COLUMNS, which Exposed's comparison relies on.
private fun JdbcTransaction.prefetchedH2Types(jdbc: Connection, table: Table): Map<String, String> {
    if (currentDialect !is H2Dialect) return emptyMap()
    return buildMap {
        jdbc.createStatement().use { statement ->
            statement.executeQuery("SHOW COLUMNS FROM ${identity(table)}").use { rows ->
                while (rows.next()) put(rows.getString("FIELD"), rows.getString("TYPE").uppercase())
            }
        }
    }
}
