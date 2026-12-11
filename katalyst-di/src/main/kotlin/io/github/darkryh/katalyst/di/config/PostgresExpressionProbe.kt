@file:OptIn(org.jetbrains.exposed.v1.core.InternalApi::class)

package io.github.darkryh.katalyst.di.config

import org.jetbrains.exposed.v1.core.CheckConstraint
import org.jetbrains.exposed.v1.core.Index
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection
import java.sql.SQLException
import java.util.UUID

/**
 * Compares CHECK constraints and index predicates or expressions on PostgreSQL by letting the
 * server normalize both sides. The model's definitions are recreated on a temporary copy of the
 * table inside a savepoint that is always rolled back, so the live table is never touched.
 */
internal class PostgresExpressionProbe(private val transaction: JdbcTransaction, private val metadata: SchemaDriftMetadata) {
    private val jdbc = transaction.connection.connection as Connection

    internal class Findings {
        val missing = mutableListOf<List<String>>()
        val changed = mutableListOf<List<String>>()
        val extra = mutableListOf<String>()
        val unvalidated = mutableListOf<String>()
        val validationStatements = mutableListOf<String>()
    }

    fun inspect(table: Table): Findings {
        val relation = metadata.sqlName(metadata.nameOf(table))
        // Exposed renders these via Expression.toString() (QueryBuilder(prepared = false))
        // and removes the table qualifier from column references for use in CHECK DDL.
        val declarations = table.checkConstraints()
        val names = metadata.postgresCheckNames(declarations.map { it.checkName })
        val model = names.zip(declarations).toMap()
        val live = metadata.postgresChecks(relation).associateBy { it.name }
        val comparable = model.filterKeys { it in live }
        val expected = if (comparable.isEmpty()) emptyMap() else probe(relation, comparable)

        return Findings().apply {
            for ((name, check) in model) {
                val identifier = metadata.quoteIdentifier(name)
                val add = addCheck(relation, identifier, check)
                val actual = live[name]
                if (actual == null) {
                    missing += listOf(add)
                    continue
                }
                val definition = expected[name]
                val expressionChanged = definition != null && definition != actual.definition
                if (expressionChanged) {
                    changed += listOf("ALTER TABLE $relation DROP CONSTRAINT $identifier", add)
                }
                if (!actual.validated) {
                    unvalidated += "$relation.$identifier"
                    if (!expressionChanged) validationStatements += "ALTER TABLE $relation VALIDATE CONSTRAINT $identifier"
                }
            }
            for (name in live.keys - model.keys) {
                if (!isExposedRangeCheck(table, name)) {
                    extra += "constraint $relation.${metadata.quoteIdentifier(name)}"
                }
            }
        }
    }

    private fun probe(table: String, checks: Map<String, CheckConstraint>): Map<String, String> {
        val failures = mutableMapOf<String, Exception>()
        val definitions = inTemporaryCopy(table, failures, checks.keys) { probe ->
            for ((name, check) in checks) {
                attempt(name, failures) { execute(addCheck(probe, metadata.quoteIdentifier(name), check)) }
            }
            metadata.postgresChecks(probe).associate { it.name to it.definition }
        }
        for (name in checks.keys - definitions.keys) notCompared(table, "CHECK", name, failures[name])
        return definitions
    }

    /** What PostgreSQL stores for a partial index's predicate and an expression index's expressions. */
    data class IndexDefinition(val predicate: String?, val expressions: String?)

    /** The server-normalized definitions of the partial and expression [indexes] of [table]. */
    fun indexDefinitions(table: Table, indexes: List<Index>): Map<String, IndexDefinition> {
        if (indexes.isEmpty()) return emptyMap()
        val relation = metadata.sqlName(metadata.nameOf(table))
        val owner = transaction.identity(table)
        val names = indexes.associateBy { metadata.storedIdentifier(transaction.db.identifierManager.cutIfNecessaryAndQuote(it.indexName)) }
        val failures = mutableMapOf<String, Exception>()
        val definitions = inTemporaryCopy(relation, failures, names.keys) { probe ->
            for ((name, index) in names) {
                attempt(name, failures) {
                    // Predicates and expressions qualify columns by the live table, which the copy is not.
                    index.createStatement().forEach { execute(it.replaceFirst(" ON $owner ", " ON $probe ").replace("$owner.", "")) }
                }
            }
            metadata.postgresIndexDefinitions(probe)
        }
        for (name in names.keys - definitions.keys) notCompared(relation, "index", name, failures[name])
        return definitions
    }

    private fun <T> attempt(name: String, failures: MutableMap<String, Exception>, step: () -> T) {
        val savepoint = jdbc.setSavepoint()
        try {
            step()
        } catch (failure: SQLException) {
            jdbc.rollback(savepoint)
            failures[name] = failure
        } finally {
            jdbc.releaseSavepoint(savepoint)
        }
    }

    private fun <T> inTemporaryCopy(
        table: String,
        failures: MutableMap<String, Exception>,
        names: Collection<String>,
        compare: (String) -> Map<String, T>,
    ): Map<String, T> {
        val temp = "katalyst_check_${UUID.randomUUID().toString().replace("-", "")}"
        val savepoint = jdbc.setSavepoint()
        return try {
            execute("CREATE TEMP TABLE $temp (LIKE $table INCLUDING DEFAULTS)")
            compare("pg_temp.$temp")
        } catch (failure: SQLException) {
            names.forEach { failures.putIfAbsent(it, failure) }
            emptyMap()
        } finally {
            jdbc.rollback(savepoint)
            jdbc.releaseSavepoint(savepoint)
        }
    }

    private fun execute(sql: String) {
        jdbc.createStatement().use { it.execute(sql) }
    }

    private fun addCheck(table: String, name: String, check: CheckConstraint): String =
        "ALTER TABLE $table ADD CONSTRAINT $name CHECK (${check.checkOp})"

    private fun notCompared(table: String, kind: String, name: String, failure: Exception?) {
        val reason = failure ?: IllegalStateException("The temporary definition was absent from the catalog")
        schemaDriftLogger.warn(
            "{} {}.{} not compared ({}). Enable DEBUG for {} for details.",
            kind, table, metadata.quoteIdentifier(name), reason.message.orEmpty().lineSequence().first(),
            schemaDriftLogger.name,
        )
        schemaDriftLogger.debug("PostgreSQL {} probe failed for $table.${metadata.quoteIdentifier(name)}", kind, reason)
    }

    private fun isExposedRangeCheck(table: Table, name: String): Boolean {
        // Older or differently typed Exposed models can leave a generated numeric range check
        // behind. The current model's checks are matched above before applying this convention.
        val tableName = table.tableName.filterNot { it in "\"'`" }.replace('.', '_')
        val prefix = "chk_${tableName}_"
        return name.startsWith(prefix, ignoreCase = true) &&
            generatedRange.containsMatchIn(name.substring(prefix.length))
    }

    private companion object {
        val generatedRange = Regex("^(?:signed|unsigned)_(?:byte|short|integer|long)_", RegexOption.IGNORE_CASE)
    }
}
