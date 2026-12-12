package io.github.darkryh.katalyst.database

import io.github.darkryh.katalyst.core.annotation.KatalystInternalApi
import io.github.darkryh.katalyst.core.startup.StartupPhaseTimer
import org.jetbrains.exposed.v1.core.CheckConstraint
import org.jetbrains.exposed.v1.core.ForeignKeyConstraint
import org.jetbrains.exposed.v1.core.Index
import org.jetbrains.exposed.v1.core.Key
import org.jetbrains.exposed.v1.core.Schema
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.statements.StatementInterceptor
import org.jetbrains.exposed.v1.core.vendors.MysqlDialect
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.core.vendors.SQLiteDialect
import org.jetbrains.exposed.v1.core.vendors.currentDialect
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.exists
import org.jetbrains.exposed.v1.jdbc.transactions.currentOrNull
import org.jetbrains.exposed.v1.jdbc.transactions.transactionManager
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
    requireCurrentForItsDatabase("ensureAdditiveSchema")
    if (tables.isEmpty()) return emptyList()
    readCatalogFresh()
    unresolvedReferences(tables.asList()).firstOrNull()?.let { throw IllegalStateException(it.describe()) }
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

/**
 * A foreign key from [table] to [target], a table outside the set being managed that does not
 * exist in the database.
 *
 * Katalyst manages exactly the tables it is given. A table they merely reference is a prerequisite:
 * it is never created on their behalf, because nothing marked it as part of the schema. Creating,
 * adding columns to, and validating a table all use this one rule.
 */
@KatalystInternalApi
class UnresolvedReference(val table: String, val target: String) {
    /** The instruction shown to the user. */
    fun describe(): String =
        "Table $table has a foreign key to $target, which is not managed here and does not exist. " +
            "Create $target with a migration first, or manage it too: mark it as a SchemaTable, " +
            "or pass it to ensureSchema alongside $table."
}

/** The prerequisite tables that [tables] reference, are not among [tables], and are absent from the database. */
@KatalystInternalApi
fun JdbcTransaction.unresolvedReferences(tables: Collection<Table>): List<UnresolvedReference> {
    val managed = tables.toSet()
    val present = mutableMapOf<Table, Boolean>()
    return tables.flatMap { table ->
        table.foreignKeys.map { it.targetTable }.distinct()
            .filter { it !in managed && !present.getOrPut(it) { it.exists() } }
            .map { UnresolvedReference(identity(table), identity(it)) }
    }
}

/**
 * Drops Exposed's catalog caches so the rest of this transaction reads the catalog through its own
 * connection, as it is now.
 *
 * Exposed keeps those caches per database, bound to the connection of whichever transaction filled
 * them. Read from a later transaction they describe the catalog as it was then, and once that
 * connection is closed (always, on an unpooled database) the next lookup they have not answered
 * yet fails. Every schema operation calls this before its first catalog lookup.
 */
@KatalystInternalApi
fun JdbcTransaction.readCatalogFresh() {
    requireCurrentForItsDatabase("readCatalogFresh")
    currentDialectMetadata.resetCaches()
    currentDialectMetadata.resetSchemaCaches()
}

/**
 * Fails fast when schema work is aimed at a transaction that is not the one currently active for
 * its own database, such as a finished transaction or one belonging to another database. Schema
 * statements and the catalog caches they reset must never run against a different database than
 * the one the caller means.
 */
@KatalystInternalApi
fun JdbcTransaction.requireCurrentForItsDatabase(operation: String) {
    check(db.transactionManager.currentOrNull() === this) {
        "$operation must run in the transaction that is currently active for its database " +
            "(${db.url}); this transaction is finished or belongs to a different scope. " +
            "Use the transaction the enclosing transaction block was opened with."
    }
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
    readCatalogFresh()

    val existingTables = measureStartup("schema-table-exists", timingEnabled) {
        tables.filter { it.exists() }
    }
    if (existingTables.isEmpty()) return emptyList()

    val liveColumns = measureStartup("schema-column-read", timingEnabled) { liveColumnNames(existingTables) }
    val statements = buildList {
        existingTables.forEach { table ->
            val live = liveColumns[table].orEmpty()
            if (live.isEmpty()) return@forEach
            val missing = table.columns.filter { column -> liveColumnName(column, live) == null }
            missing.forEach { column -> addAll(column.ddl) }
            // A failed run can leave its columns without the indexes it meant to build, and DDL
            // that commits implicitly keeps those columns. Check every index, not just new columns'.
            missingIndexes(table).forEach { index -> addAll(index.createStatement()) }
            // The same holds for foreign keys and CHECK constraints, which a failed run may not have added.
            missingForeignKeys(table).forEach { addAll(it.createStatement()) }
            missingChecks(table).forEach { addAll(it.createStatement()) }
        }
    }

    // Execute individually so a failure identifies the exact ADD COLUMN or index. A column's own
    // DDL can already include its foreign key.
    val distinct = statements.distinct()
    executeDdl(distinct, inBatch = false)
    return distinct
}

/**
 * The model's indexes that the live [table] lacks. An index is present when its name exists or,
 * for a plain index, when another index already covers the same ordered columns with the same
 * uniqueness. Partial and expression indexes are matched by name only.
 */
private fun JdbcTransaction.missingIndexes(table: Table): List<Index> {
    if (table.indices.isEmpty()) return emptyList()
    val live = currentDialectMetadata.existingIndices(table)[table].orEmpty()
    val names = buildSet {
        live.mapTo(this) { storedIdentifier(it.indexName) }
        if (currentDialect is PostgreSQLDialect) addAll(postgresIndexNames(table))
    }
    return table.indices.filter { model ->
        val modelName = storedIdentifier(db.identifierManager.cutIfNecessaryAndQuote(model.indexName))
        val plain = model.filterCondition == null && model.functions.isNullOrEmpty()
        val columns = model.columns.map { storedIdentifier(identity(it)) }
        modelName !in names && !(plain && live.any { existing ->
            existing.unique == model.unique && existing.filterCondition == null &&
                existing.functions.isNullOrEmpty() && existing.columns.map { storedIdentifier(identity(it)) } == columns
        })
    }
}

/** The model's foreign keys that the live [table] lacks, matched by ordered columns and target table. */
private fun JdbcTransaction.missingForeignKeys(table: Table): List<ForeignKeyConstraint> {
    if (table.foreignKeys.isEmpty() || currentDialect is SQLiteDialect) return emptyList()
    val jdbc = connection.connection as Connection
    val mysql = currentDialect is MysqlDialect
    val schema = db.identifierManager.inProperCase(table.schemaName ?: (if (mysql) jdbc.catalog else jdbc.schema).orEmpty())
    val live = jdbc.metaData.getImportedKeys(if (mysql) schema else jdbc.catalog, if (mysql) null else schema, table.nameInDatabaseCaseUnquoted()).use { rows ->
        buildList { while (rows.next()) add(Triple(rows.getString("FK_NAME").orEmpty(), rows.getInt("KEY_SEQ"), rows.getString("FKCOLUMN_NAME") to rows.getString("PKTABLE_NAME"))) }
    }.groupBy { it.first }.values.map { parts ->
        val ordered = parts.sortedBy { it.second }
        ordered.map { it.third.first } to ordered.first().third.second
    }
    fun same(a: String, b: String) = a == b || (currentDialect !is PostgreSQLDialect && a.equals(b, ignoreCase = true))
    return table.foreignKeys.filter { model ->
        val columns = model.from.map { storedIdentifier(identity(it)) }
        val target = model.targetTable.nameInDatabaseCaseUnquoted()
        live.none { (liveColumns, liveTarget) ->
            same(liveTarget, target) && liveColumns.size == columns.size && liveColumns.zip(columns).all { (l, m) -> same(l, m) }
        }
    }
}

/** The model's named CHECK constraints that the live [table] lacks, on engines that can add them. */
private fun JdbcTransaction.missingChecks(table: Table): List<CheckConstraint> {
    if (!currentDialect.supportsAlterCheckConstraint) return emptyList()
    val declared = table.checkConstraints()
    if (declared.isEmpty()) return emptyList()
    val live = currentDialectMetadata.existingCheckConstraints(table)[table].orEmpty()
        .map { storedIdentifier(it.checkName) }.toSet()
    val stored = if (currentDialect is PostgreSQLDialect) {
        postgresStoredNames(declared.map { it.checkName })
    } else {
        declared.map { storedIdentifier(db.identifierManager.cutIfNecessaryAndQuote(it.checkName)) }
    }
    return declared.filterIndexed { index, _ -> stored[index] !in live }
}

// PostgreSQL clips identifiers to 63 bytes, not characters, so only the server knows the stored name.
private fun JdbcTransaction.postgresStoredNames(names: List<String>): List<String> {
    val jdbc = connection.connection as Connection
    return names.map { name ->
        jdbc.prepareStatement("SELECT (pg_catalog.parse_ident(?))[1]::pg_catalog.name::text").use {
            it.setString(1, name)
            it.executeQuery().use { rows -> rows.next(); rows.getString(1) }
        }
    }
}

private fun JdbcTransaction.postgresIndexNames(table: Table): List<String> {
    val jdbc = connection.connection as Connection
    val schema = db.identifierManager.inProperCase(table.schemaName ?: jdbc.schema.orEmpty())
    return jdbc.prepareStatement("SELECT indexname FROM pg_catalog.pg_indexes WHERE schemaname = ? AND tablename = ?").use {
        it.setString(1, schema)
        it.setString(2, table.nameInDatabaseCaseUnquoted())
        it.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
    }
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
        return liveColumns(tables).mapValues { (_, columns) -> columns.map { it.name } }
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
