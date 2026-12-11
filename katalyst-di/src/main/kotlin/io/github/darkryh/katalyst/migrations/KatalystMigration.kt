package io.github.darkryh.katalyst.migrations

import io.github.darkryh.katalyst.core.annotation.KatalystInternalApi
import io.github.darkryh.katalyst.database.ensureAdditiveSchema
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction

/**
 * Marker interface for Exposed-style database migrations that Katalyst can
 * auto-discover and execute. Keeping this interface in the `katalyst-di`
 * module ensures the scanner can always find migration classes even when the
 * optional runtime feature is not on the classpath.
 */
interface KatalystMigration {
    /** Unique identifier, usually timestamp-based (e.g., `20241009_add_users`). */
    val id: String

    /** Human-readable description shown in logs. */
    val description: String get() = id

    /** Hash used to detect drift. Override the ID fallback to detect changes to the migration body. */
    val checksum: String get() = id

    /** Version key used for ordering; defaults to parsing a numeric prefix from [id]. */
    val version: Long
        get() = id.takeWhile { it.isDigit() }.toLongOrNull() ?: Long.MAX_VALUE

    /** Environment tags (e.g., `dev`, `prod`, `seed`). */
    val tags: Set<String> get() = emptySet()

    /** Whether a failure should abort bootstrap immediately. */
    val blocking: Boolean get() = true

    /** Whether the migration must run inside a transaction. */
    val transactional: Boolean get() = true

    /** Apply the schema change. */
    fun up()

    /**
     * Creates missing schemas, tables, columns and indexes for the given [tables]. This is strictly
     * additive and never drops or retypes an existing database object. It uses the current [Table]
     * definitions, unlike a migration written with frozen SQL.
     *
     * Runs in the migration's current Exposed transaction. When a non-transactional migration
     * has no active transaction on the migration database, the call opens one for its own work.
     *
     * @return The executed SQL statements, or an empty list when nothing is missing.
     * @throws IllegalStateException if there is no active transaction or migration database.
     */
    fun ensureSchema(vararg tables: Table): List<String> {
        val database = migrationDatabase.get()
        val current = TransactionManager.currentOrNull()
        if (current != null && (database == null || current.db === database)) {
            return current.ensureAdditiveSchema(tables)
        }
        checkNotNull(database) { "ensureSchema requires an active Exposed transaction or a migration run by MigrationRunner" }
        return transaction(database) { ensureAdditiveSchema(tables) }
    }

    /** Optional rollback hook. */
    fun down() {}
}

private val migrationDatabase = ThreadLocal<Database>()

/** Makes the runner's database available during a synchronous non-transactional migration. */
@KatalystInternalApi
fun <T> withMigrationDatabase(database: Database, block: () -> T): T {
    val previous = migrationDatabase.get()
    migrationDatabase.set(database)
    return try {
        block()
    } finally {
        if (previous == null) migrationDatabase.remove() else migrationDatabase.set(previous)
    }
}
