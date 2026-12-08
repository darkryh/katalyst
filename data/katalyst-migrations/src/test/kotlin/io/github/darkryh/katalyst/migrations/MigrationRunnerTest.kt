package io.github.darkryh.katalyst.migrations

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.github.darkryh.katalyst.migrations.sql.SqlMigration
import io.github.darkryh.katalyst.migrations.internal.MigrationHistoryTable
import io.github.darkryh.katalyst.migrations.util.legacyHashStatements
import org.slf4j.LoggerFactory
import io.github.darkryh.katalyst.config.DatabaseConfig
import io.github.darkryh.katalyst.database.DatabaseFactory
import io.github.darkryh.katalyst.migrations.options.MigrationOptions
import io.github.darkryh.katalyst.migrations.runner.MigrationState
import io.github.darkryh.katalyst.migrations.runner.MigrationRunner
import io.github.darkryh.katalyst.migrations.telemetry.MigrationTelemetry
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction

class MigrationRunnerTest {

    private lateinit var databaseFactory: DatabaseFactory

    @BeforeTest
    fun setup() {
        MigrationTelemetry.reset()
        databaseFactory = DatabaseFactory.create(
            DatabaseConfig(
                url = "jdbc:h2:mem:katalyst-migrations-test-${System.nanoTime()};DB_CLOSE_DELAY=-1",
                driver = "org.h2.Driver",
                username = "sa",
                password = ""
            )
        )
    }

    @AfterTest
    fun tearDown() {
        runCatching { databaseFactory.close() }
    }

    @Test
    fun `applies migrations sequentially`() {
        val runner = MigrationRunner(databaseFactory, MigrationOptions())

        runner.runMigrations(listOf(CreateFooTableMigration, CreateBarTableMigration))

        transaction(databaseFactory.database) {
            FooTable.insertSample()
            BarTable.insertSample()

            assertEquals(1, FooTable.selectAll().count())
            assertEquals(1, BarTable.selectAll().count())
        }
    }

    @Test
    fun `respects tag filters`() {
        val options = MigrationOptions(includeTags = setOf("prod"))
        val runner = MigrationRunner(databaseFactory, options)

        runner.runMigrations(listOf(DevSeedMigration))

        transaction(databaseFactory.database) {
            SchemaUtils.create(SeededTable)
            assertEquals(0, SeededTable.selectAll().count())
        }
    }

    @Test
    fun `rejects duplicate migration ids before execution`() {
        val runner = MigrationRunner(databaseFactory, MigrationOptions())

        val error = assertFailsWith<IllegalArgumentException> {
            runner.runMigrations(listOf(DuplicateMigrationA, DuplicateMigrationB))
        }

        assertTrue(error.message.orEmpty().contains("Duplicate migration id"))
    }

    @Test
    fun `validate reports duplicate migration ids without executing`() {
        val runner = MigrationRunner(databaseFactory, MigrationOptions())

        val result = runner.validateMigrations(listOf(DuplicateMigrationA, DuplicateMigrationB))

        assertFalse(result.valid)
        assertTrue(result.errors.single().contains("Duplicate migration id"))
    }

    @Test
    fun `validate reports checksum drift for applied migrations`() {
        val runner = MigrationRunner(databaseFactory, MigrationOptions())

        runner.runMigrations(listOf(ChecksumMigration(checksum = "original")))

        val result = runner.validateMigrations(listOf(ChecksumMigration(checksum = "changed")))

        assertFalse(result.valid)
        assertTrue(result.errors.single().contains("Checksum mismatch for migration checksum_drift"))

        val status = runner.status(listOf(ChecksumMigration(checksum = "changed"))).migrations.single()
        assertEquals("original", status.checksumDb)
        assertEquals("changed", status.checksumCode)
    }

    @Test
    fun `status reports pending and applied migrations`() {
        val runner = MigrationRunner(databaseFactory, MigrationOptions())

        runner.runMigrations(listOf(StatusAppliedMigration))

        val report = runner.status(listOf(StatusAppliedMigration, StatusPendingMigration))

        val applied = report.migrations.single { it.id == "status_applied" }
        val pending = report.migrations.single { it.id == "status_pending" }
        assertEquals(MigrationState.APPLIED, applied.state)
        assertEquals(StatusAppliedMigration.checksum, applied.checksumCode)
        assertEquals(StatusAppliedMigration.checksum, applied.checksumDb)
        assertEquals(MigrationState.PENDING, pending.state)
        assertEquals(StatusPendingMigration.checksum, pending.checksumCode)
        assertEquals(null, pending.checksumDb)
        assertEquals(listOf("status_pending"), report.pending.map { it.id })
        assertTrue(report.historyReadable)
    }

    @Test
    fun `status reports filtered migrations`() {
        val runner = MigrationRunner(databaseFactory, MigrationOptions(includeTags = setOf("prod")))

        val report = runner.status(listOf(DevSeedMigration))

        assertEquals(MigrationState.FILTERED, report.migrations.single().state)
    }

    @Test
    fun `status reports baselined migration with both checksums`() {
        val migration = RecordingMigration("1_baselined")
        val runner = MigrationRunner(
            databaseFactory,
            MigrationOptions(baselineVersion = migration.id),
        )

        val revisionBefore = MigrationTelemetry.statusRevision
        runner.runMigrations(listOf(migration))
        val status = runner.status(listOf(migration)).migrations.single()

        assertFalse(migration.executed)
        assertEquals(MigrationState.BASELINED, status.state)
        assertEquals(migration.checksum, status.checksumCode)
        assertEquals(migration.checksum, status.checksumDb)
        assertTrue(MigrationTelemetry.statusRevision > revisionBefore)
    }

    @Test
    fun `status reports genuine database-only row as unknown applied`() {
        val runner = MigrationRunner(databaseFactory, MigrationOptions())
        runner.runMigrations(listOf(StatusAppliedMigration))

        val status = runner.status(emptyList()).migrations.single()

        assertEquals(MigrationState.UNKNOWN_APPLIED, status.state)
        assertEquals(null, status.checksumCode)
        assertEquals(StatusAppliedMigration.checksum, status.checksumDb)
    }

    @Test
    fun `missing history table is a readable empty history`() {
        val runner = MigrationRunner(databaseFactory, MigrationOptions())

        val report = runner.status(listOf(StatusPendingMigration))

        assertTrue(report.historyReadable)
        assertEquals(null, report.historyError)
        assertEquals(MigrationState.PENDING, report.migrations.single().state)
    }

    @Test
    fun `unavailable database marks history unreadable instead of fabricating pending state`() {
        val runner = MigrationRunner(databaseFactory, MigrationOptions())
        databaseFactory.close()

        val report = runner.status(listOf(StatusPendingMigration))
        val validation = runner.validateMigrations(listOf(StatusPendingMigration))

        assertFalse(report.historyReadable)
        assertTrue(report.historyError?.isNotBlank() == true)
        assertFalse(validation.valid)
        assertTrue(validation.errors.any { it.startsWith("Migration history is unreadable:") })
    }

    @Test
    fun `successful migration advances the status revision after history commits`() {
        val runner = MigrationRunner(databaseFactory, MigrationOptions())
        val revisionBefore = MigrationTelemetry.statusRevision

        runner.runMigrations(listOf(StatusAppliedMigration))

        assertTrue(MigrationTelemetry.statusRevision > revisionBefore)
    }

    @Test
    fun `dry run returns pending migrations without executing them`() {
        val runner = MigrationRunner(databaseFactory, MigrationOptions())
        val migration = RecordingMigration("dry_run_pending")

        val report = runner.dryRun(listOf(migration))

        assertEquals(1, report.count)
        assertEquals("dry_run_pending", report.pending.single().id)
        assertFalse(migration.executed)
    }

    @Test
    fun `reloads successful matching history after a migration reports failure`() {
        val history = MigrationHistoryTable(MigrationOptions().schemaTable)
        val migration = object : KatalystMigration {
            override val id = "concurrent_winner"
            override val checksum = "revision_1"
            override val transactional = false

            override fun up() {
                // Simulate a runner outside the lock protocol recording a committed success.
                val winningId = id
                val winningChecksum = checksum
                transaction(databaseFactory.database) {
                    history.insert {
                        it[migrationId] = winningId
                        it[history.checksum] = winningChecksum
                        it[executionTimeMs] = 0
                        it[executedAtEpochMs] = 0
                        it[status] = "SUCCESS"
                    }
                }
                error("Migration outcome was not acknowledged")
            }
        }
        val runner = MigrationRunner(databaseFactory, MigrationOptions())
        runner.runMigrations(listOf(migration))
        assertEquals(MigrationState.APPLIED, runner.status(listOf(migration)).migrations.single().state)
    }

    @Test
    fun `legacy SQL checksum is accepted without rewriting history`() {
        val statements = listOf("CREATE TABLE legacy_payload (id INT PRIMARY KEY)", "INSERT INTO legacy_payload VALUES (1)")
        val migration = object : SqlMigration() {
            override val id = "legacy"
            override fun statements(): List<String> = statements
        }
        val runner = MigrationRunner(databaseFactory, MigrationOptions())
        val legacy = legacyHashStatements(statements)

        runner.runMigrations(listOf(migration))
        assertEquals(migration.checksum, runner.status(listOf(migration)).migrations.single().checksumDb)
        transaction(databaseFactory.database) {
            exec("UPDATE katalyst_schema_migrations SET checksum = '$legacy' WHERE migration_id = 'legacy'")
        }

        assertTrue(runner.validateMigrations(listOf(migration)).valid)
        runner.runMigrations(listOf(migration))
        assertEquals(legacy, runner.status(listOf(migration)).migrations.single().checksumDb)
    }

    @Test
    fun `each default checksum emits one warning during a run`() {
        val logger = LoggerFactory.getLogger(MigrationRunner::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            val default = RecordingMigration("with_default")
            val explicit = object : KatalystMigration {
                override val id = "with_explicit"
                override val checksum = "revision_1"
                override fun up() = Unit
            }
            MigrationRunner(databaseFactory, MigrationOptions()).runMigrations(listOf(default, explicit))
            val warnings = appender.list.filter { it.level == Level.WARN && "checksum defaults to id" in it.formattedMessage }
            assertEquals(1, warnings.size)
            assertTrue("with_default" in warnings.single().formattedMessage)
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
    }

    @Test
    fun `target includes the whole boundary version and respects explicit versions`() {
        val boundary = RecordingMigration("2_boundary")
        var explicitRan = false
        val explicit = object : KatalystMigration {
            override val id = "99_out_of_order"
            override val version = 1L
            override fun up() { explicitRan = true }
        }
        val later = RecordingMigration("3_later")
        MigrationRunner(databaseFactory, MigrationOptions(targetVersion = "2")).runMigrations(listOf(boundary, explicit, later))
        assertTrue(boundary.executed)
        assertTrue(explicitRan)
        assertFalse(later.executed)
    }

    @Test
    fun `target version uses numeric migration ordering`() {
        val runner = MigrationRunner(databaseFactory, MigrationOptions(targetVersion = "2"))

        runner.runMigrations(listOf(TargetVersionMigration10, TargetVersionMigration2))

        transaction(databaseFactory.database) {
            assertEquals(1, TargetVersionTable.selectAll().count())
        }
    }
}

private object FooTable : Table("foo_table") {
    val id = integer("id").autoIncrement()
    val name = varchar("name", 32)
    override val primaryKey = PrimaryKey(id)

    fun insertSample() {
        insert {
            it[name] = "foo"
        }
    }
}

private object BarTable : Table("bar_table") {
    val id = integer("id").autoIncrement()
    val name = varchar("name", 32)
    override val primaryKey = PrimaryKey(id)

    fun insertSample() {
        insert {
            it[name] = "bar"
        }
    }
}

private object SeededTable : Table("seeded_table") {
    val id = integer("id").autoIncrement()
    override val primaryKey = PrimaryKey(id)
}

private object TargetVersionTable : Table("target_version_table") {
    val id = integer("id").autoIncrement()
    val migrationSource = varchar("source", 32)
    override val primaryKey = PrimaryKey(id)
}

private object CreateFooTableMigration : KatalystMigration {
    override val id: String = "2024100901_create_foo"
    override fun up() {
        SchemaUtils.create(FooTable)
    }
}

private object CreateBarTableMigration : KatalystMigration {
    override val id: String = "2024100902_create_bar"
    override fun up() {
        SchemaUtils.create(BarTable)
    }
}

private object DevSeedMigration : KatalystMigration {
    override val id: String = "2024100903_dev_seed"
    override val tags: Set<String> = setOf("dev")

    override fun up() {
        SchemaUtils.create(SeededTable)
        SeededTable.insert { }
    }
}

private object DuplicateMigrationA : KatalystMigration {
    override val id: String = "duplicate"
    override fun up() = Unit
}

private object DuplicateMigrationB : KatalystMigration {
    override val id: String = "duplicate"
    override fun up() = Unit
}

private class ChecksumMigration(
    override val checksum: String,
) : KatalystMigration {
    override val id: String = "checksum_drift"
    override fun up() = Unit
}

private object StatusAppliedMigration : KatalystMigration {
    override val id: String = "status_applied"
    override fun up() = Unit
}

private object StatusPendingMigration : KatalystMigration {
    override val id: String = "status_pending"
    override fun up() = Unit
}

private class RecordingMigration(
    override val id: String,
) : KatalystMigration {
    var executed: Boolean = false

    override fun up() {
        executed = true
    }
}

private object TargetVersionMigration2 : KatalystMigration {
    override val id: String = "2"
    override fun up() {
        SchemaUtils.create(TargetVersionTable)
        TargetVersionTable.insert {
            it[migrationSource] = "two"
        }
    }
}

private object TargetVersionMigration10 : KatalystMigration {
    override val id: String = "10"
    override fun up() {
        SchemaUtils.create(TargetVersionTable)
        TargetVersionTable.insert {
            it[migrationSource] = "ten"
        }
    }
}
