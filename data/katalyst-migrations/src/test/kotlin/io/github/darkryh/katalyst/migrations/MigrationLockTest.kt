package io.github.darkryh.katalyst.migrations

import io.github.darkryh.katalyst.config.DatabaseConfig
import io.github.darkryh.katalyst.database.DatabaseFactory
import io.github.darkryh.katalyst.migrations.internal.withMigrationLock
import io.github.darkryh.katalyst.migrations.options.MigrationOptions
import io.github.darkryh.katalyst.migrations.runner.MigrationRunner
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MigrationLockTest {
    @Test
    fun `a live runner keeps its lock past the stale threshold`() {
        val config = DatabaseConfig(
            "jdbc:h2:mem:${UUID.randomUUID()}", "org.h2.Driver", "sa", "",
            maxPoolSize = 1, minIdleConnections = 1,
        )
        DatabaseFactory.create(config).use { first ->
            DatabaseFactory.create(config).use { second ->
                val staleTimeout = Duration.ofMillis(300)
                val options = MigrationOptions(staleLockTimeout = staleTimeout)
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val contenderStarted = CountDownLatch(1)
                val executions = AtomicInteger()
                val migration = object : KatalystMigration {
                    override val id = "1_live_lock"
                    override fun up() {
                        if (executions.incrementAndGet() == 1) {
                            // Force the migration to hold its pool's only connection.
                            transaction { exec("SELECT 1") }
                            entered.countDown()
                            check(release.await(10, TimeUnit.SECONDS))
                        }
                    }
                }
                Executors.newFixedThreadPool(2).use { workers ->
                    val a = workers.submit { MigrationRunner(first, options).runMigrations(listOf(migration)) }
                    try {
                        assertTrue(entered.await(5, TimeUnit.SECONDS))
                        val acquiredAt = timestamp(second)
                        val b = workers.submit {
                            contenderStarted.countDown()
                            MigrationRunner(second, options).runMigrations(listOf(migration))
                        }
                        assertTrue(contenderStarted.await(5, TimeUnit.SECONDS))

                        awaitCondition { timestamp(second) > acquiredAt + staleTimeout.toMillis() }
                        assertFalse(b.isDone, "The contender must wait while the owner is heartbeating")
                        assertEquals(1, executions.get())
                        release.countDown()
                        a.get(5, TimeUnit.SECONDS)
                        b.get(5, TimeUnit.SECONDS)
                        assertEquals(1, executions.get())
                    } finally {
                        release.countDown()
                    }
                }
            }
        }
    }

    @Test
    fun `heartbeat reports lost ownership and preserves the replacement row`() = withDatabase { factory ->
        val error = assertFailsWith<IllegalStateException> {
            withMigrationLock(factory, Duration.ofMillis(150)) { checkOwnership ->
                replaceOwner(factory)
                awaitCondition { runCatching { checkOwnership() }.isFailure }
                checkOwnership()
            }
        }
        assertContains(error.cause?.message.orEmpty(), "Lost ownership")
        assertEquals("replacement", owner(factory))
    }

    @Test
    fun `runner reclaims a stale lock and releases its replacement`() = withDatabase { factory ->
        val timeout = Duration.ofMinutes(1)
        seedLock(factory, System.currentTimeMillis() - timeout.plusSeconds(1).toMillis())
        var executions = 0
        val migration = object : KatalystMigration {
            override val id = "1_probe"
            override fun up() {
                assertNotEquals("previous", owner(factory))
                executions++
            }
        }

        MigrationRunner(factory, MigrationOptions(staleLockTimeout = timeout))
            .runMigrations(listOf(migration))

        assertEquals(1, executions)
        assertNull(owner(factory))
    }

    @Test
    fun `fresh lock survives a wait timeout with manual cleanup instructions`() = withDatabase { factory ->
        seedLock(factory, System.currentTimeMillis())

        val error = assertFailsWith<IllegalStateException> {
            withMigrationLock(factory, Duration.ofMinutes(10), waitTimeout = Duration.ofMillis(60)) {
                error("A fresh lock must block the migration")
            }
        }

        assertContains(error.message.orEmpty(), "Timed out")
        assertContains(error.message.orEmpty(), "DELETE FROM katalyst_migration_lock WHERE lock_id = 1")
        assertEquals("previous", owner(factory))
    }

    @Test
    fun `release preserves a replacement owned by another runner`() = withDatabase { factory ->
        withMigrationLock(factory, Duration.ofMinutes(10)) {
            replaceOwner(factory)
        }

        assertEquals("replacement", owner(factory))
    }

    @Test
    fun `runner can upgrade and reclaim a legacy lock row`() = withDatabase { factory ->
        transaction(factory.database) {
            exec("CREATE TABLE katalyst_migration_lock (lock_id INT PRIMARY KEY)")
            exec("INSERT INTO katalyst_migration_lock VALUES (1)")
        }

        withMigrationLock(factory, Duration.ofMinutes(10)) {
            assertNotEquals("unknown (legacy)", owner(factory))
        }
        assertNull(owner(factory))
    }

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Timed out waiting for a lock transition" }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10))
        }
    }

    private fun timestamp(factory: DatabaseFactory): Long = transaction(factory.database) {
        exec("SELECT locked_at FROM katalyst_migration_lock WHERE lock_id = 1") {
            if (it.next()) it.getLong(1) else 0L
        } ?: 0L
    }

    private fun replaceOwner(factory: DatabaseFactory) {
        transaction(factory.database) {
            exec("UPDATE katalyst_migration_lock SET owner = 'replacement' WHERE lock_id = 1")
        }
    }

    private fun seedLock(factory: DatabaseFactory, lockedAt: Long) {
        transaction(factory.database) {
            exec("CREATE TABLE katalyst_migration_lock (lock_id INT PRIMARY KEY, locked_at BIGINT NOT NULL, owner VARCHAR(128) NOT NULL)")
            exec("INSERT INTO katalyst_migration_lock VALUES (1, $lockedAt, 'previous')")
        }
    }

    private fun owner(factory: DatabaseFactory): String? = transaction(factory.database) {
        exec("SELECT owner FROM katalyst_migration_lock WHERE lock_id = 1") {
            if (it.next()) it.getString(1) else null
        }
    }

    private fun withDatabase(test: (DatabaseFactory) -> Unit) {
        DatabaseFactory.create(DatabaseConfig("jdbc:h2:mem:${UUID.randomUUID()}", "org.h2.Driver", "sa", ""))
            .use(test)
    }
}
