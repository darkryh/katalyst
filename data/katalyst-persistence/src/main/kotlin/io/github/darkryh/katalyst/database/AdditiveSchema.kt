package io.github.darkryh.katalyst.database

import io.github.darkryh.katalyst.core.annotation.KatalystInternalApi
import io.github.darkryh.katalyst.core.startup.StartupPhaseTimer
import org.jetbrains.exposed.v1.core.CheckConstraint
import org.jetbrains.exposed.v1.core.ForeignKeyConstraint
import org.jetbrains.exposed.v1.core.Index
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.Key
import org.jetbrains.exposed.v1.core.Schema
import org.jetbrains.exposed.v1.core.SchemaUtilityApi
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.autoIncColumnType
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
    val external = tables.flatMap { table -> table.foreignKeys.map { it.targetTable } }.toSet() - managed
    val present = if (currentDialect is PostgreSQLDialect) existingPostgresTables(external) else external.filter { it.exists() }.toSet()
    return tables.flatMap { table ->
        table.foreignKeys.map { it.targetTable }.distinct()
            .filter { it !in managed && it !in present }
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

internal fun JdbcTransaction.createMissingTables(tables: Array<out Table>, inBatch: Boolean): List<String> {
    val statements = if (currentDialect is PostgreSQLDialect) {
        // SchemaUtils.createStatements would walk the references again and recreate the indexes
        // of any partitioned parent it mistakes for a new table.
        val ordered = SchemaUtils.sortTablesByReferences(tables.asList())
        val existing = existingPostgresTables(ordered)
        PostgresCreation.statements(ordered.filterNot { it in existing })
    } else SchemaUtils.createStatements(*tables)
    executeDdl(statements, inBatch)
    return statements
}

@OptIn(InternalApi::class)
private object PostgresCreation : SchemaUtilityApi() {
    fun statements(missing: List<Table>): List<String> {
        val deferred = mutableListOf<String>()
        val create = missing.flatMap { table ->
            val sequence = table.autoIncColumn?.autoIncColumnType?.sequence?.takeIf { currentDialectMetadata.sequenceExists(it) }
            val (statements, alter) = tableDdlWithoutExistingSequence(table, sequence)
            deferred += alter
            statements
        }
        return create + deferred
    }
}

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
        if (currentDialect is PostgreSQLDialect) existingPostgresTables(tables.asList()).toList()
        else tables.filter { it.exists() }
    }
    if (existingTables.isEmpty()) return emptyList()

    val live = measureStartup("schema-catalog-read", timingEnabled) { liveTables(existingTables) }
    val checks = storedCheckNames(existingTables)
    val statements = buildList {
        for (table in existingTables) {
            val current = live.getValue(table)
            if (current.columns.isEmpty()) continue
            val missing = table.columns.filter { column -> liveColumnName(column, current.columns) == null }
            missing.forEach { column -> addAll(column.ddl) }
            // A failed run can leave its columns without the indexes it meant to build, and DDL
            // that commits implicitly keeps those columns. Check every index, not just new columns'.
            missingIndexes(table, current.indexes).forEach { index -> addAll(index.createStatement()) }
            // The same holds for foreign keys and CHECK constraints, which a failed run may not have added.
            missingForeignKeys(table, current.foreignKeys).forEach { addAll(it.createStatement()) }
            val present = current.checks.mapTo(hashSetOf()) { storedName(it) }
            checks[table].orEmpty().forEach { (check, name) -> if (name !in present) addAll(check.createStatement()) }
        }
    }

    // Execute individually so a failure identifies the exact ADD COLUMN or index. A column's own
    // DDL can already include its foreign key.
    val distinct = statements.distinct()
    executeDdl(distinct, inBatch = false)
    return distinct
}

/** [name] from the catalog. PostgreSQL returns exactly what it stores. Other engines can fold it once more. */
private fun JdbcTransaction.storedName(name: String): String =
    if (currentDialect is PostgreSQLDialect) name else storedIdentifier(name)

private fun JdbcTransaction.sameName(a: String, b: String): Boolean =
    a == b || currentDialect !is PostgreSQLDialect && a.equals(b, ignoreCase = true)

/**
 * The model's indexes that the [live] ones do not cover. An index is present when its name exists or,
 * for a plain index, when another index already covers the same ordered columns with the same
 * uniqueness. Partial and expression indexes are matched by name only.
 */
private fun JdbcTransaction.missingIndexes(table: Table, live: List<LiveIndex>): List<Index> {
    val names = live.mapTo(hashSetOf()) { storedName(it.name) }
    return table.indices.filter { model ->
        val name = storedIdentifier(db.identifierManager.cutIfNecessaryAndQuote(model.indexName))
        val plain = model.filterCondition == null && model.functions.isNullOrEmpty()
        val columns = model.columns.map { storedIdentifier(identity(it)) }
        name !in names && !(plain && live.any { it.plain && !it.primary && it.unique == model.unique && sameNames(it.columns, columns) })
    }
}

/** The model's foreign keys that the [live] ones do not cover, matched by both ordered column lists and the qualified target. */
private fun JdbcTransaction.missingForeignKeys(table: Table, live: List<LiveForeignKey>): List<ForeignKeyConstraint> {
    if (currentDialect is SQLiteDialect) return emptyList()
    return table.foreignKeys.filter { model ->
        val columns = model.from.map { storedIdentifier(identity(it)) }
        val target = model.targetTable.nameInDatabaseCaseUnquoted()
        val schema = model.targetTable.schemaName?.let { storedIdentifier(it) }
        val referenced = model.target.map { storedIdentifier(identity(it)) }
        live.none {
            val sameSchema = if (schema == null) it.visible else it.targetSchema.equals(schema, ignoreCase = !it.exactTableNames)
            sameSchema && it.target.equals(target, ignoreCase = !it.exactTableNames) &&
                sameNames(it.columns, columns) && sameNames(it.targetColumns, referenced)
        }
    }
}

private fun JdbcTransaction.sameNames(a: List<String>, b: List<String>): Boolean =
    a.size == b.size && a.zip(b).all { (one, other) -> sameName(one, other) }

/** The named CHECK constraints of the models with the name the database stores, on engines that can add them. */
private fun JdbcTransaction.storedCheckNames(tables: List<Table>): Map<Table, List<Pair<CheckConstraint, String>>> {
    if (!currentDialect.supportsAlterCheckConstraint) return emptyMap()
    val declared = tables.flatMap { table -> table.checkConstraints().map { table to it } }
    val stored = if (currentDialect is PostgreSQLDialect) {
        postgresStoredNames(declared.map { it.second.checkName })
    } else {
        declared.map { storedIdentifier(db.identifierManager.cutIfNecessaryAndQuote(it.second.checkName)) }
    }
    return declared.zip(stored).groupBy({ it.first.first }, { it.first.second to it.second })
}

// PostgreSQL clips identifiers to 63 bytes, not characters, so only the server knows the stored name.
private fun JdbcTransaction.postgresStoredNames(names: List<String>): List<String> {
    if (names.isEmpty()) return emptyList()
    val jdbc = connection.connection as Connection
    val array = jdbc.createArrayOf("text", names.toTypedArray())
    try {
        return jdbc.prepareStatement(
            "SELECT (pg_catalog.parse_ident(name))[1]::pg_catalog.name::text FROM unnest(?) WITH ORDINALITY n(name, position) ORDER BY position",
        ).use {
            it.setArray(1, array)
            it.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
        }
    } finally {
        array.free()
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
