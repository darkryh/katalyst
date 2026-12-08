package io.github.darkryh.katalyst.migrations

import io.github.darkryh.katalyst.config.DatabaseConfig
import io.github.darkryh.katalyst.database.DatabaseFactory
import io.github.darkryh.katalyst.migrations.internal.withMigrationLock
import io.github.darkryh.katalyst.migrations.options.MigrationOptions
import io.github.darkryh.katalyst.migrations.runner.MigrationRunner
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.time.Duration
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class MigrationLockTest {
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
            transaction(factory.database) {
                exec("DELETE FROM katalyst_migration_lock WHERE lock_id = 1")
                exec("INSERT INTO katalyst_migration_lock VALUES (1, ${System.currentTimeMillis()}, 'replacement')")
            }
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
