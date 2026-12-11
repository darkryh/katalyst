package io.github.darkryh.katalyst.di.config

import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.Schema
import org.jetbrains.exposed.v1.core.SchemaUtilityApi
import org.jetbrains.exposed.v1.core.Sequence
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.autoIncColumnType
import org.jetbrains.exposed.v1.core.isAutoInc
import org.jetbrains.exposed.v1.core.vendors.ColumnMetadata
import org.jetbrains.exposed.v1.core.vendors.H2Dialect
import org.jetbrains.exposed.v1.core.vendors.MysqlDialect
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.core.vendors.SQLiteDialect
import org.jetbrains.exposed.v1.core.vendors.currentDialect
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.exists
import org.jetbrains.exposed.v1.jdbc.vendors.currentDialectMetadata
import org.slf4j.LoggerFactory

private val logger = LoggerFactory.getLogger("io.github.darkryh.katalyst.di.config.SchemaDrift")
private const val STATEMENT_LIMIT = 50

internal class SchemaDrift(
    val missing: List<List<String>>,
    val changed: List<List<String>>,
    val extra: Set<String>,
    deferred: List<String>,
) {
    // A difference can need multiple statements, such as replacing an FK or an index.
    val statements = (missing.flatten() + deferred + changed.flatten()).distinct()
}

internal fun reportSchemaDrift(drift: SchemaDrift, failOnPendingStatements: Boolean) {
    if (drift.extra.isNotEmpty()) {
        logger.info(
            "{} database object(s) are not described by the model and were not checked (enable DEBUG for {} to list them)",
            drift.extra.size,
            logger.name,
        )
        if (logger.isDebugEnabled) {
            logger.debug(drift.extra.sorted().joinToString(separator = "\n", prefix = "Extra database objects:\n"))
        }
    }
    val statements = drift.statements
    if (statements.isEmpty()) return

    val heading = "Database schema differs from the model: ${drift.missing.size} missing, " +
        "${drift.changed.size} changed object(s). Apply these with a migration:"
    val listed = statements.take(STATEMENT_LIMIT).map(::formatStatement)
    val message = buildString {
        append(heading)
        listed.forEach { append('\n').append(it) }
        if (statements.size > STATEMENT_LIMIT) {
            append("\n… and ${statements.size - STATEMENT_LIMIT} more (enable DEBUG for ${logger.name} for the full list)")
        }
    }
    if (logger.isDebugEnabled) {
        val all = listed + statements.drop(STATEMENT_LIMIT).map(::formatStatement)
        logger.debug(all.joinToString(separator = "\n", prefix = "$heading\n"))
    }
    if (failOnPendingStatements) error(message)
    logger.warn(message)
}

// Exposed emits schema-qualified and dialect-quoted identifiers. Keep the SQL as emitted
// and derive a label only for statement forms that identify the owning table.
private const val IDENTIFIER = """(?:"(?:[^"]|"")*"|`(?:[^`]|``)*`|\[(?:[^\]]|\]\])*\]|[\w$]+)"""
private const val QUALIFIED_NAME = """$IDENTIFIER(?:\.$IDENTIFIER)*"""
private val tableDdl = Regex(
    """^(?:ALTER TABLE|CREATE TABLE|DROP TABLE)\s+(?:(?:IF (?:NOT )?EXISTS|ONLY)\s+)*($QUALIFIED_NAME)""",
    RegexOption.IGNORE_CASE,
)
private val indexDdl = Regex(
    """^(?:CREATE (?:UNIQUE )?|DROP )INDEX\s+(?:IF (?:NOT )?EXISTS\s+)?$QUALIFIED_NAME\s+ON\s+($QUALIFIED_NAME)""",
    RegexOption.IGNORE_CASE,
)

private fun formatStatement(sql: String): String {
    val line = sql.replace("\r", "\\r").replace("\n", "\\n")
    val table = tableDdl.find(line)?.groupValues?.get(1) ?: indexDdl.find(line)?.groupValues?.get(1)
    return if (table == null) line else "[$table] $line"
}

internal fun JdbcTransaction.inspectSchema(tables: Array<out Table>): SchemaDrift =
    SchemaInspection(this, SchemaUtils.sortTablesByReferences(tables.asList()).filter { it in tables }).inspect()

@OptIn(InternalApi::class)
private class SchemaInspection(
    private val transaction: JdbcTransaction,
    private val tables: List<Table>,
) : SchemaUtilityApi() {
    private val dialect = currentDialect
    private val dialectMetadata = currentDialectMetadata
    private val metadata = SchemaDriftMetadata(transaction, tables)
    private val missing = mutableListOf<List<String>>()
    private val changed = mutableListOf<List<String>>()
    private val extra = linkedSetOf<String>()
    private val implicitSequences = mutableMapOf<Column<*>, DatabaseObjectName>()

    fun inspect(): SchemaDrift {
        val (existing, absent) = tables.partition { it.exists() }
        val columns = if (existing.isEmpty()) emptyMap() else dialectMetadata.tableColumns(*existing.toTypedArray())
        absent.mapNotNull { it.schemaName }.distinct().map(::Schema).filterNot { it.exists() }
            .forEach { missing.addStatements(it.createStatement()) }
        inspectSequences(columns)
        val deferred = mutableListOf<String>()
        for (table in absent) {
            // Sequences have already been classified with schema-aware names. Defer cycle-breaking
            // ALTER statements until the referenced tables have been created.
            val (create, alter) = table.ddl.filterNot { it.startsWith("CREATE SEQUENCE ", ignoreCase = true) }
                .partition { !it.startsWith("ALTER TABLE ", ignoreCase = true) }
            missing.addStatements(create + table.indices.flatMap { it.createStatement() })
            deferred += alter
        }

        if (existing.isNotEmpty()) inspectExistingTables(existing, columns)
        // Deferred FKs belong to the missing tables already counted above.
        return SchemaDrift(missing, changed, extra, deferred)
    }

    private fun inspectExistingTables(tables: List<Table>, columns: Map<Table, List<ColumnMetadata>>) {
        val keys = dialectMetadata.existingPrimaryKeys(*tables.toTypedArray())
        val indexes = metadata.indexes(tables)
        val checks = if (dialect.supportsAlterCheckConstraint) {
            dialectMetadata.existingCheckConstraints(*tables.toTypedArray())
        } else {
            emptyMap()
        }
        val (missingChecks, extraChecks) = checks.filterAndLogMissingAndUnmappedCheckConstraints(
            withLogs = false, tables = tables.toTypedArray(),
        )
        missingChecks.forEach { missing.addStatements(it.createStatement()) }

        for (table in tables) {
            val tableName = metadata.nameOf(table)
            val liveColumns = columns[table].orEmpty()
            val missingColumns = inspectColumns(table, liveColumns)
            val primaryKey = table.primaryKey
            if (primaryKey == null) {
                keys[table]?.let { extra += "constraint ${metadata.sqlName(tableName)}.${metadata.quoteIdentifier(it.name)}" }
            } else if (keys[table] == null && dialect !is SQLiteDialect &&
                transaction.db.supportsAlterTableWithAddColumn && primaryKey.columns.none { it in missingColumns }
            ) {
                val name = primaryKey.name.takeUnless { it == "pk_${table.tableNameWithoutSchemeSanitized}" }
                missing.addStatements(listOf(dialect.addPrimaryKey(table, name, *primaryKey.columns)))
            }

            val foreignKeys = if (dialect is SQLiteDialect) emptyList() else metadata.foreignKeys(table)
            inspectForeignKeys(table, foreignKeys)
            inspectIndexes(table, indexes[table].orEmpty(), foreignKeys)
        }
        val names = tables.associateBy { transaction.identity(it) }
        for (check in extraChecks) {
            val table = names.getValue(check.tableName)
            extra += "constraint ${metadata.sqlName(metadata.nameOf(table))}.${metadata.quoteIdentifier(metadata.storedIdentifier(check.checkName))}"
        }
    }

    private fun inspectColumns(table: Table, live: List<ColumnMetadata>): Set<Column<*>> {
        val remaining = live.toMutableList()
        val missingColumns = mutableSetOf<Column<*>>()
        for (column in table.columns) {
            val name = metadata.storedIdentifier(transaction.identity(column))
            val existing = remaining.firstOrNull { it.name == name }
                ?: remaining.firstOrNull { it.name.equals(column.nameUnquoted(), ignoreCase = true) }
            if (existing == null) {
                missingColumns += column
                missing.addStatements(column.ddl)
                continue
            }
            remaining.remove(existing)
            if (transaction.db.supportsAlterTableWithAddColumn) {
                changed.addStatements(columnChanges(column, existing))
            }
        }
        val name = metadata.sqlName(metadata.nameOf(table))
        remaining.forEach { extra += "column $name.${metadata.quoteIdentifier(it.name)}" }
        return missingColumns
    }

    private fun columnChanges(column: Column<*>, existing: ColumnMetadata): List<String> {
        // Exposed's column comparator also generates table-level DDL. Give it a view of one
        // existing column so every statement it emits describes that column's definition.
        val mapping = object : Table(column.table.tableName) {
            override val columns = listOf(column)
        }
        val statements = mutableListOf<String>()
        mapping.mapMissingColumnStatementsTo(statements, listOf(existing), null, true) { live, model ->
            !dialectMetadata.areEquivalentColumnTypes(live.sqlType, live.jdbcType, model.columnType.sqlType())
        }
        val sequence = implicitSequences[column] ?: return statements
        val sequenceName = metadata.sqlName(sequence)
        val columnName = metadata.quoteIdentifier(metadata.storedIdentifier(transaction.identity(column)))
        val owner = metadata.sqlName(metadata.nameOf(column.table)) + "." + columnName
        val tableName = column.table.tableName
        val unquotedFallback = "${tableName.replace("\"", "")}_${column.name}_seq"
        val fallback = if ('.' in tableName) "\"$unquotedFallback\"" else unquotedFallback
        // Exposed otherwise quotes the table and schema as one name in the sequence/owner DDL.
        return statements.map {
            if (it.startsWith("ALTER SEQUENCE ") && " OWNED BY " in it) {
                "ALTER SEQUENCE $sequenceName OWNED BY $owner"
            } else {
                it.replaceFirst("nextval('$fallback')", "nextval('${sequenceName.replace("'", "''")}')")
            }
        }
    }

    private fun inspectForeignKeys(table: Table, keys: List<LiveForeignKey>) {
        val remaining = keys.toMutableList()
        for (model in table.foreignKeys) {
            val columns = model.from.map { metadata.storedIdentifier(transaction.identity(it)) }
            val targetColumns = model.target.map { metadata.storedIdentifier(transaction.identity(it)) }
            val target = metadata.nameOf(model.targetTable)
            val name = metadata.storedIdentifier(model.fkName)
            fun LiveForeignKey.sameReference() =
                this.columns == columns && this.target == target && this.targetColumns == targetColumns
            fun LiveForeignKey.matches() = sameReference() &&
                equivalentRule(updateRule, model.updateRule) && equivalentRule(deleteRule, model.deleteRule)

            val existing = remaining.firstOrNull { it.name == name }
                ?: remaining.firstOrNull { it.matches() }
                ?: remaining.firstOrNull { it.sameReference() }
            if (existing == null) {
                missing.addStatements(model.createDdl())
            } else {
                remaining.remove(existing)
                if (!existing.matches()) {
                    val drop = if (dialect is PostgreSQLDialect) {
                        listOf("ALTER TABLE ${transaction.identity(table)} DROP CONSTRAINT ${metadata.quoteIdentifier(existing.name)}")
                    } else {
                        model.copy(name = metadata.quoteIdentifier(existing.name)).dropStatement()
                    }
                    changed.addStatements(drop + model.createDdl())
                }
            }
        }
        val tableName = metadata.sqlName(metadata.nameOf(table))
        remaining.forEach { extra += "constraint $tableName.${metadata.quoteIdentifier(it.name)}" }
    }

    private fun equivalentRule(actual: ReferenceOption?, expected: ReferenceOption?): Boolean =
        actual == expected || ((dialect is H2Dialect || dialect is MysqlDialect) &&
            actual in restrictiveRules && expected in restrictiveRules)

    private fun inspectIndexes(table: Table, indexes: List<LiveIndex>, keys: List<LiveForeignKey>) {
        val remaining = indexes.filterNot { dialect is SQLiteDialect && it.name.startsWith("sqlite_") }.toMutableList()
        val tableName = metadata.nameOf(table)
        for (model in table.indices) {
            val name = metadata.storedIdentifier(transaction.db.identifierManager.cutIfNecessaryAndQuote(model.indexName))
            val columns = model.columns.map { metadata.storedIdentifier(transaction.identity(it)) }
            val partial = model.filterCondition != null
            val functional = !model.functions.isNullOrEmpty()
            fun LiveIndex.matches() = this.columns == columns && unique == model.unique &&
                this.partial == partial && this.functional == functional &&
                (model.indexType == null || type == null || model.indexType.equals(type, ignoreCase = true))

            val existing = remaining.firstOrNull { it.name == name }
                ?: remaining.firstOrNull { !partial && !functional && it.matches() }
            if (existing == null) {
                missing.addStatements(model.createStatement())
            } else {
                remaining.remove(existing)
                if (!existing.matches()) {
                    val drop = if (dialect is PostgreSQLDialect) {
                        existing.constraint?.let {
                            "ALTER TABLE ${metadata.sqlName(tableName)} DROP CONSTRAINT ${metadata.quoteIdentifier(it)}"
                        } ?: "DROP INDEX IF EXISTS ${metadata.sqlName(tableName.child(existing.name))}"
                    } else {
                        dialect.dropIndex(transaction.identity(table), existing.name, existing.unique, existing.partial || existing.functional)
                    }
                    changed.addStatements(listOf(drop) + model.createStatement())
                }
            }
        }
        for (index in remaining) {
            // H2 and MySQL may provide backing indexes automatically for foreign keys.
            if ((dialect is H2Dialect || dialect is MysqlDialect) && keys.any { it.columns == index.columns }) continue
            extra += "index ${metadata.sqlName(tableName.child(index.name))}"
        }
    }

    private fun inspectSequences(columns: Map<Table, List<ColumnMetadata>>) {
        if (!dialect.supportsCreateSequence) return
        val live = metadata.sequences()
        val byName = live.associateBy { it.name }
        val byOwner = live.filter { it.owner != null }.associateBy { it.owner to it.column }
        val expected = mutableSetOf<DatabaseObjectName>()
        for (table in tables) {
            val tableName = metadata.nameOf(table)
            for (column in table.columns.filter { it.columnType.isAutoInc }) {
                val explicit = column.autoIncColumnType?.sequence
                val name = if (explicit != null) {
                    metadata.declaredName(explicit.identifier)
                } else if (dialect is PostgreSQLDialect) {
                    val columnName = metadata.storedIdentifier(transaction.identity(column))
                    // Adding a serial column also creates its sequence.
                    if (columns[table].orEmpty().none { it.name.equals(columnName, ignoreCase = true) }) continue
                    (byOwner[tableName to columnName]?.name ?: tableName.child("${tableName.name}_${columnName}_seq"))
                        .also { implicitSequences[column] = it }
                } else {
                    continue
                }
                if (expected.add(name) && name !in byName) {
                    val sequence = explicit ?: Sequence(name.name, startWith = 1, minValue = 1, maxValue = dialect.sequenceMaxValue)
                    val prefix = if (dialect.supportsIfNotExists) "CREATE SEQUENCE IF NOT EXISTS " else "CREATE SEQUENCE "
                    val ddl = sequence.createStatement().map {
                        it.replaceRange(prefix.length, prefix.length + sequence.identifier.length, metadata.sqlName(name))
                    }
                    missing.addStatements(ddl)
                }
            }
        }
        val schemas = tables.map { metadata.nameOf(it).schema }.toSet()
        for (sequence in live) {
            val inScope = sequence.owner?.let { owner -> tables.any { metadata.nameOf(it) == owner } }
                ?: (sequence.name.schema in schemas)
            if (inScope && sequence.name !in expected) extra += "sequence ${metadata.sqlName(sequence.name)}"
        }
    }

    private fun MutableList<List<String>>.addStatements(statements: List<String>) {
        val nonEmpty = statements.filter { it.isNotBlank() }
        if (nonEmpty.isNotEmpty()) add(nonEmpty)
    }

    private companion object {
        val restrictiveRules = setOf(ReferenceOption.NO_ACTION, ReferenceOption.RESTRICT)
    }
}
