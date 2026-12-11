package io.github.darkryh.katalyst.migrations

import io.github.darkryh.katalyst.core.annotation.KatalystInternalApi
import io.github.darkryh.katalyst.database.ensureAdditiveSchema
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.currentOrNull
import org.jetbrains.exposed.v1.jdbc.transactions.transactionManager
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
     * Runs in the migration's current Exposed transaction on the database of the `MigrationRunner`
     * that started it. When a non-transactional migration has no active transaction on that
     * database, the call opens one for its own work. The call resolves the database from the
     * calling thread, so work that moves to another thread or dispatcher must call
     * [migrationContext] first and use the returned [MigrationContext].
     *
     * @return The executed SQL statements, or an empty list when nothing is missing.
     * @throws IllegalStateException if the calling thread has no migration database and no active
     * transaction.
     */
    fun ensureSchema(vararg tables: Table): List<String> = migrationContext().ensureSchema(*tables)

    /**
     * The migration database, capturable on the thread that runs [up] and usable from any thread.
     * Capture it before switching dispatchers when other threads need [MigrationContext.ensureSchema].
     *
     * @throws IllegalStateException if the calling thread has no migration database and no active
     * transaction.
     */
    fun migrationContext(): MigrationContext {
        val database = migrationDatabase.get() ?: TransactionManager.currentOrNull()?.db
        return MigrationContext(
            checkNotNull(database) {
                "A migration database is bound only to the thread that runs the migration. " +
                    "Call migrationContext() in up(), before changing threads or dispatchers, and call " +
                    "ensureSchema on that context; or run on a thread with an active Exposed transaction."
            },
        )
    }

    /** Optional rollback hook. */
    fun down() {}
}

private val migrationDatabase = ThreadLocal<Database>()

/** Binds the runner's database to the calling thread while a migration body runs. */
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

/**
 * The database a migration runs against, independent of the calling thread.
 *
 * A context obtained from [KatalystMigration.migrationContext] acts on the runner's database even
 * on a thread the runner never touched. Work on another thread cannot join the runner's
 * transaction, so [ensureSchema] there commits on its own.
 */
class MigrationContext internal constructor(private val database: Database) {
    /**
     * Creates missing schemas, tables, columns and indexes for [tables] on the migration database,
     * additively like [KatalystMigration.ensureSchema]. A transaction already active on this thread
     * for that database is reused, and any other database's transaction on this thread is left alone.
     * Without one, the call opens and commits its own.
     *
     * @return The executed SQL statements, or an empty list when nothing is missing.
     */
    fun ensureSchema(vararg tables: Table): List<String> {
        val active = database.transactionManager.currentOrNull()
        return active?.ensureAdditiveSchema(tables) ?: transaction(database) { ensureAdditiveSchema(tables) }
    }
}
