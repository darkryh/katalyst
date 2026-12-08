package io.github.darkryh.katalyst.migrations.internal

import io.github.darkryh.katalyst.database.DatabaseFactory
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.exists
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.inTopLevelTransaction
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.slf4j.LoggerFactory
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

private const val LOCK_KEY = 0x4B4154414C595354L
private const val LOCK_WAIT_SECONDS = 30
private val logger = LoggerFactory.getLogger(MigrationLockTable::class.java)

private object MigrationLockTable : Table("katalyst_migration_lock") {
    val lockId = integer("lock_id")
    val lockedAt = long("locked_at").default(0L)
    val owner = varchar("owner", 128).default("unknown (legacy)")
    override val primaryKey = PrimaryKey(lockId)
}

internal fun withMigrationLock(
    factory: DatabaseFactory,
    staleLockTimeout: Duration,
    waitTimeout: Duration = Duration.ofSeconds(LOCK_WAIT_SECONDS.toLong()),
    run: (checkOwnership: () -> Unit) -> Unit,
) {
    val database = factory.database
    check(TransactionManager.currentOrNull() == null) {
        "Run Katalyst migrations outside an existing transaction"
    }
    if (database.dialect is PostgreSQLDialect) {
        // A dedicated physical session holds the lock without consuming a pool slot or
        // returning a still-locked session to the pool if the unlock fails.
        factory.openDedicatedConnection().use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("SELECT pg_advisory_lock($LOCK_KEY)")
                runWithRelease({ run {} }) {
                    statement.execute("SELECT pg_advisory_unlock($LOCK_KEY)")
                }
            }
        }
        return
    }

    try {
        inTopLevelTransaction(database) {
            queryTimeout = LOCK_WAIT_SECONDS
            SchemaUtils.create(MigrationLockTable)
        }
    } catch (error: SQLException) {
        // Some dialects cannot issue CREATE TABLE IF NOT EXISTS. A concurrent
        // creator may win after Exposed's existence check.
        val exists = runCatching {
            inTopLevelTransaction(database) { MigrationLockTable.exists() }
        }.getOrDefault(false)
        if (!exists) throw error
    }
    // An early beta worktree can already have the original lock_id-only table.
    // Its row, if present, gets the legacy defaults and is immediately reclaimable.
    try {
        factory.addMissingColumns(MigrationLockTable)
    } catch (error: SQLException) {
        // A concurrent bootstrap may have added the columns first.
        if (runCatching { factory.addMissingColumns(MigrationLockTable) }.isFailure) throw error
    }

    val ownerToken = "${ProcessHandle.current().pid()}-${UUID.randomUUID()}"
    val waitNanos = waitTimeout.toNanos()
    val start = System.nanoTime()
    while (true) {
        try {
            inTopLevelTransaction(database) {
                val remaining = waitNanos - (System.nanoTime() - start)
                queryTimeout = (TimeUnit.NANOSECONDS.toSeconds(remaining).toInt() + 1).coerceAtLeast(1)
                MigrationLockTable.insert {
                    it[lockId] = 1
                    it[lockedAt] = System.currentTimeMillis()
                    it[owner] = ownerToken
                }
            }
            break
        } catch (error: SQLException) {
            if (!error.isDuplicateLock()) throw error
            val reclaimedOwner = try {
                reclaimStaleLock(database, staleLockTimeout)
            } catch (reclaimError: SQLException) {
                // A concurrent conditional delete can lose with a serialization
                // failure under repeatable-read isolation.
                if (reclaimError.causes().none { it.sqlState == "40001" }) throw reclaimError
                null
            }
            if (reclaimedOwner != null) {
                logger.warn("Reclaimed stale Katalyst migration lock previously owned by {}", reclaimedOwner)
            }
            val remaining = waitNanos - (System.nanoTime() - start)
            check(remaining > 0) {
                "Timed out waiting for the Katalyst migration lock in katalyst_migration_lock. " +
                    "After confirming the owner is no longer running migrations, clear it with: " +
                    "DELETE FROM katalyst_migration_lock WHERE lock_id = 1;"
            }
            if (reclaimedOwner != null) continue
            try {
                TimeUnit.NANOSECONDS.sleep(minOf(remaining, TimeUnit.MILLISECONDS.toNanos(25)))
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw interrupted
            }
        }
    }
    runWithRelease({ withLockHeartbeat(factory, ownerToken, staleLockTimeout, run) }) {
        inTopLevelTransaction(database) {
            MigrationLockTable.deleteWhere { (lockId eq 1) and (owner eq ownerToken) }
        }
    }
}

private fun withLockHeartbeat(
    factory: DatabaseFactory,
    ownerToken: String,
    staleLockTimeout: Duration,
    run: (checkOwnership: () -> Unit) -> Unit,
) {
    // The migration can hold the only pooled connection for the duration of its body.
    factory.openDedicatedConnection().use { connection ->
        connection.autoCommit = true
        connection.prepareStatement(
            "UPDATE katalyst_migration_lock SET locked_at = CASE WHEN locked_at >= ? THEN locked_at + 1 ELSE ? END " +
                "WHERE lock_id = 1 AND owner = ?",
        ).use { update ->
            update.queryTimeout = LOCK_WAIT_SECONDS
            update.setString(3, ownerToken)
            fun refresh() {
                val now = System.currentTimeMillis()
                update.setLong(1, now)
                update.setLong(2, now)
                check(update.executeUpdate() == 1) { "Lost ownership of the Katalyst migration lock" }
            }

            refresh()
            val stop = CountDownLatch(1)
            val failure = AtomicReference<Exception>()
            val interval = staleLockTimeout.dividedBy(3).toMillis().coerceAtLeast(1)
            val heartbeat = thread(isDaemon = true, name = "katalyst-migration-heartbeat") {
                try {
                    while (!stop.await(interval, TimeUnit.MILLISECONDS)) refresh()
                } catch (error: Exception) {
                    failure.set(error)
                }
            }

            fun checkOwnership() {
                failure.get()?.let { throw IllegalStateException("Katalyst migration lock heartbeat failed", it) }
            }

            try {
                run(::checkOwnership)
            } finally {
                stop.countDown()
                var interrupted = false
                while (heartbeat.isAlive) {
                    try {
                        heartbeat.join()
                    } catch (_: InterruptedException) {
                        interrupted = true
                    }
                }
                if (interrupted) Thread.currentThread().interrupt()
            }
            checkOwnership()
        }
    }
}

private fun reclaimStaleLock(database: Database, staleLockTimeout: Duration): String? =
    inTopLevelTransaction(database) {
        queryTimeout = LOCK_WAIT_SECONDS
        val lock = MigrationLockTable
        val observed = lock.selectAll().where { lock.lockId eq 1 }.singleOrNull()
            ?: return@inTopLevelTransaction null
        val acquiredAt = observed[lock.lockedAt]
        val previousOwner = observed[lock.owner]
        val age = Duration.between(Instant.ofEpochMilli(acquiredAt), Instant.now())
        if (age <= staleLockTimeout) return@inTopLevelTransaction null

        val deleted = lock.deleteWhere {
            (lockId eq 1) and (lockedAt eq acquiredAt) and (owner eq previousOwner)
        }
        previousOwner.takeIf { deleted == 1 }
    }

private fun SQLException.causes(): Sequence<SQLException> =
    generateSequence<Throwable>(this) { it.cause }.filterIsInstance<SQLException>()

private fun SQLException.isDuplicateLock(): Boolean =
    causes().any { error ->
        when (error.sqlState) {
            "23505" -> true
            "23000" -> error.errorCode in setOf(1, 19, 1062, 2601, 2627)
            null -> error.errorCode == 19 // SQLite reports SQLITE_CONSTRAINT without a SQL state.
            else -> false
        }
    }

private fun runWithRelease(run: () -> Unit, release: () -> Unit) {
    var failure: Throwable? = null
    try {
        run()
    } catch (error: Throwable) {
        failure = error
        throw error
    } finally {
        try {
            release()
        } catch (error: Throwable) {
            if (failure == null) throw error
            if (failure !== error) failure.addSuppressed(error)
        }
    }
}
