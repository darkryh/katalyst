package io.github.darkryh.katalyst.database

import io.github.darkryh.katalyst.core.annotation.KatalystInternalApi
import io.github.darkryh.katalyst.core.startup.StartupPhaseTimer
import org.jetbrains.exposed.v1.core.Key
import org.jetbrains.exposed.v1.core.Schema
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.statements.StatementInterceptor
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.core.vendors.currentDialect
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.exists
import org.jetbrains.exposed.v1.jdbc.vendors.currentDialectMetadata
import org.slf4j.Logger
import java.sql.Connection

/**
 * Creates missing schemas, tables and optionally columns in the current transaction.
 * Returns the executed SQL and leaves transaction completion to the caller.
 */
@KatalystInternalApi
fun JdbcTransaction.ensureAdditiveSchema(
    tables: Array<out Table>,
    createMissingColumns: Boolean = true,
    startupLogger: Logger? = null,
): List<String> {
    if (tables.isEmpty()) return emptyList()
    trackMetadataResetOnRollback()

    val schemas = tables.mapNotNullTo(linkedSetOf()) { table -> table.schemaName?.let(::Schema) }
    val schemaStatements = if (schemas.isEmpty()) {
        emptyList()
    } else {
        createMissingSchemas(schemas, inBatch = schemas.size > 1).also { statements ->
            if (statements.isNotEmpty()) {
                currentDialectMetadata.resetSchemaCaches()
            }
            startupLogger?.info("Created {} schema(s) for discovered tables", schemas.size)
        }
    }

    val timingEnabled = startupLogger != null
    val tableStatements = measureStartup("schema-create-tables", timingEnabled) {
        createMissingTables(tables, inBatch = tables.size > 1).also { statements ->
            if (statements.isNotEmpty()) {
                currentDialectMetadata.resetCaches()
            }
        }
    }
    startupLogger?.info("Created {} table(s)", tables.size)

    val columnStatements = if (createMissingColumns) {
        measureStartup("schema-add-columns", timingEnabled) {
            try {
                addMissingTableColumns(tables, timingEnabled)
            } catch (failure: Exception) {
                throw IllegalStateException(
                    "Schema policy could not add a missing column: ${failure.message}. " +
                        "A NOT NULL column with no default cannot be added to a table that already has " +
                        "rows — make the column nullable, give it a default, add it with a migration, " +
                        "or turn column creation off with schema { createMissing(createMissingColumns = false) }.",
                    failure,
                )
            }.also { added ->
                if (added.isEmpty()) {
                    startupLogger?.debug("No missing columns to add - every existing table already matches its definition")
                } else {
                    currentDialectMetadata.resetCaches()
                    startupLogger?.info(
                        "Added {} missing column/constraint statement(s): {}",
                        added.size,
                        added.joinToString("; "),
                    )
                }
            }
        }
    } else {
        startupLogger?.debug("createMissingColumns = false - leaving columns of existing tables alone")
        emptyList()
    }
    return schemaStatements + tableStatements + columnStatements
}

internal fun JdbcTransaction.createMissingSchemas(schemas: Set<Schema>, inBatch: Boolean): List<String> =
    schemas.filterNot { it.exists() }.flatMap { it.createStatement() }.also { executeDdl(it, inBatch) }

internal fun JdbcTransaction.createMissingTables(tables: Array<out Table>, inBatch: Boolean): List<String> =
    SchemaUtils.createStatements(*tables).also { executeDdl(it, inBatch) }

private fun JdbcTransaction.executeDdl(statements: List<String>, inBatch: Boolean) {
    if (statements.isEmpty()) return
    try {
        if (inBatch) {
            execInBatch(statements)
        } else {
            statements.forEach { exec(it) }
        }
    } catch (failure: Exception) {
        // On engines with implicit DDL commits, part of a failed batch may already be visible.
        currentDialectMetadata.resetSchemaCaches()
        throw failure
    }
}

/**
 * Compares column names only. Exposed's migration diff can also rewrite existing columns and
 * constraints, which requires a migration.
 */
internal fun JdbcTransaction.addMissingTableColumns(
    tables: Array<out Table>,
    timingEnabled: Boolean = true,
): List<String> {
    if (!db.supportsAlterTableWithAddColumn) return emptyList()

    val existingTables = measureStartup("schema-table-exists", timingEnabled) {
        tables.filter { it.exists() }
    }
    if (existingTables.isEmpty()) return emptyList()

    val liveColumns = measureStartup("schema-column-read", timingEnabled) { liveColumnNames(existingTables) }
    val statements = buildList {
        existingTables.forEach { table ->
            val live = liveColumns[table].orEmpty()
            if (live.isEmpty()) return@forEach

            val missing = table.columns.filter { column ->
                live.none { it.equals(column.nameUnquoted(), ignoreCase = true) }
            }
            if (missing.isEmpty()) return@forEach

            missing.forEach { column -> addAll(column.ddl) }
            table.indices.filter { index -> index.columns.any { it in missing } }
                .forEach { index -> addAll(index.createStatement()) }
        }
    }

    // Execute individually so a failure identifies the exact ADD COLUMN or index.
    executeDdl(statements, inBatch = false)
    return statements
}

private inline fun <T> measureStartup(phase: String, enabled: Boolean, block: () -> T): T =
    if (enabled) StartupPhaseTimer.measure(phase, block = block) else block()

// Exposed caches catalog lookups per database. DDL seen by later statements in this transaction
// may have been rolled back by the time another transaction reads the cache.
private val metadataResetKey = Key<Boolean>()

private fun JdbcTransaction.trackMetadataResetOnRollback() {
    getOrCreate(metadataResetKey) {
        registerInterceptor(object : StatementInterceptor {
            override fun afterRollback(transaction: Transaction) = currentDialectMetadata.resetSchemaCaches()
        })
    }
}

/**
 * The live column names of each of [tables], which must all exist.
 *
 * Exposed's `tableColumns` asks the driver for each table separately, one catalog round trip per
 * table. On PostgreSQL a schema's columns are read with a single `getColumns` call instead, which
 * returns exactly the same names for the tables that matter: the result is matched to each table
 * by its exact name, and only the names are used. Every other database keeps Exposed's own
 * per-table reader.
 */
private fun JdbcTransaction.liveColumnNames(tables: List<Table>): Map<Table, List<String>> {
    if (currentDialect !is PostgreSQLDialect) {
        return currentDialectMetadata.tableColumns(*tables.toTypedArray())
            .mapValues { (_, columns) -> columns.map { it.name } }
    }
    val jdbc = connection.connection as Connection
    val identifiers = db.identifierManager
    val schemaOf = { table: Table -> identifiers.inProperCase(table.schemaName ?: jdbc.schema.orEmpty()) }
    val names = readPostgresColumnNames(jdbc, tables.mapTo(linkedSetOf(), schemaOf))
    val result = HashMap<Table, List<String>>()
    for (table in tables) {
        result[table] = names[schemaOf(table) to table.nameInDatabaseCaseUnquoted()].orEmpty()
    }
    return result
}
