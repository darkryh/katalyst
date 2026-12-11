package io.github.darkryh.katalyst.di.config

import io.github.darkryh.katalyst.core.annotation.KatalystInternalApi
import io.github.darkryh.katalyst.core.dsl.KatalystDslMarker

/**
 * Controls how Katalyst handles discovered tables during bootstrap.
 *
 * The default is fail-fast validation. Use [VALIDATE] in CI and production after migrations.
 * Use [CREATE_MISSING_AND_VALIDATE] with warnings enabled for long-lived development databases,
 * or [CREATE_MISSING] for local tests and disposable databases.
 */
enum class SchemaPolicy {
    /**
     * Do not inspect or modify the schema during DI bootstrap.
     */
    NONE,

    /**
     * Report missing or changed schema objects and fail startup by default.
     * Extra database objects are logged for information and never cause drift.
     * Use this in CI and production after applying migrations.
     */
    VALIDATE,

    /**
     * Create missing schemas, tables, and columns for the managed tables. New tables include
     * their indexes and constraints, and new columns include indexes that cover them. Existing
     * columns keep their types and data. Use for local tests and disposable databases.
     *
     * Set [SchemaManagementOptions.createMissingColumns] to false for table-only creation.
     */
    CREATE_MISSING,

    /**
     * Apply [CREATE_MISSING], then validate the remaining missing or changed objects.
     * Reports list up to 50 statements with the full list at DEBUG. For long-lived development
     * databases, set [SchemaManagementOptions.failOnPendingStatements] to false to warn and continue.
     */
    CREATE_MISSING_AND_VALIDATE,
}

/**
 * Schema lifecycle options applied after discovery and startup migrations.
 */
data class SchemaManagementOptions(
    val policy: SchemaPolicy = SchemaPolicy.VALIDATE,
    /**
     * Whether missing or changed objects abort startup. Applies to both [SchemaPolicy.VALIDATE]
     * and [SchemaPolicy.CREATE_MISSING_AND_VALIDATE]; set false to log a warning and continue.
     */
    val failOnPendingStatements: Boolean = true,
    /**
     * Whether the creating policies also add columns an existing table is missing, on by default.
     *
     * Applies to [SchemaPolicy.CREATE_MISSING] and [SchemaPolicy.CREATE_MISSING_AND_VALIDATE];
     * ignored by [SchemaPolicy.NONE] and [SchemaPolicy.VALIDATE], which create nothing.
     *
     * On (the default), "missing" means the same thing for a column as for a table. Set it to
     * `false` to restore table-only creation — the right call when columns are owned by real
     * migrations, or when the generated `ALTER TABLE ... ADD COLUMN` cannot succeed on a table that
     * already has rows (a `NOT NULL` column with no default). Turning it off does not hide the
     * drift: pair it with [SchemaPolicy.CREATE_MISSING_AND_VALIDATE] and the missing column is
     * reported instead of applied.
     */
    val createMissingColumns: Boolean = true,
)

@KatalystDslMarker
class SchemaManagementBuilder {
    private var policy: SchemaPolicy = SchemaPolicy.VALIDATE
    private var failOnPendingStatements: Boolean = true
    private var createMissingColumns: Boolean = true

    /** Skip schema management for every discovered table. */
    fun none() {
        policy = SchemaPolicy.NONE
    }

    /**
     * List migration SQL for missing or changed objects and fail if any remain. Extra objects are
     * informational. Use this in CI and production after migrations. Pass false to warn and continue.
     */
    fun validateOnStartup(failOnPendingStatements: Boolean = true) {
        policy = SchemaPolicy.VALIDATE
        this.failOnPendingStatements = failOnPendingStatements
    }

    /**
     * Create every missing schema, table **and column** for the managed tables. Strictly
     * additive: nothing is ever dropped or retyped. See [SchemaPolicy.CREATE_MISSING].
     *
     * @param createMissingColumns keep the default `true` to have a column added to a `Table` after
     * the first boot reach an already-existing table; pass `false` for table-only creation. See
     * [SchemaManagementOptions.createMissingColumns].
     */
    fun createMissing(createMissingColumns: Boolean = true) {
        policy = SchemaPolicy.CREATE_MISSING
        this.createMissingColumns = createMissingColumns
    }

    /**
     * Create missing schemas, tables and columns, then list migration SQL for remaining missing
     * or changed objects. For long-lived development databases, pass `failOnPendingStatements = false` to
     * warn and continue when drift remains.
     *
     * @param createMissingColumns keep the default `true` to add missing columns before validating;
     * pass `false` to have them REPORTED by the validation step rather than applied. See
     * [SchemaManagementOptions.createMissingColumns].
     */
    fun createMissingAndValidate(
        failOnPendingStatements: Boolean = true,
        createMissingColumns: Boolean = true,
    ) {
        policy = SchemaPolicy.CREATE_MISSING_AND_VALIDATE
        this.failOnPendingStatements = failOnPendingStatements
        this.createMissingColumns = createMissingColumns
    }

    /** Build the schema options for application or test bootstrap. */
    @KatalystInternalApi
    fun build(): SchemaManagementOptions =
        SchemaManagementOptions(
            policy = policy,
            failOnPendingStatements = failOnPendingStatements,
            createMissingColumns = createMissingColumns,
        )
}
