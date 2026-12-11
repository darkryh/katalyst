# Migrations

The `katalyst-migrations` module discovers `KatalystMigration` implementations under your
scanned packages and runs them with a `MigrationRunner`. It supports startup execution and
read-only operational checks (status, validate, dry-run). For a walkthrough, see
[Run database migrations](../how-to/run-migrations.md).

## KatalystMigration

```kotlin
interface KatalystMigration {
    val id: String                          // unique identifier (required)
    val description: String get() = id       // human description
    val checksum: String get() = id          // stored and validated on later runs
    val version: Long                        // ordering; defaults to numeric prefix of id
    val tags: Set<String> get() = emptySet() // for include/exclude filtering
    fun up()                                 // perform the change (required)
    fun ensureSchema(vararg tables: Table): List<String> // default additive helper
    fun migrationContext(): MigrationContext // carries the migration database to other threads
    fun down() {}                            // present, but rollback is not orchestrated
}
```

```kotlin
class CreateUsersTable : KatalystMigration {
    override val id = "2024060101_create_users"
    override val description = "Create users table"
    override val checksum = "create-users-v1"
    override val tags = setOf("prod")
    override fun up() { ensureSchema(UsersTable) }
}
```

- `id` must be unique across all migrations.
- `version` controls primary ordering and defaults to the numeric prefix of `id`. Ids that do not
  start with a digit — the Flyway-style `V2__add_users` — all share the default version and are
  ordered by `id`, comparing digit runs **numerically**: `V2__…` applies before `V10__…`.
- `checksum` is stored in the history table; a changed checksum for an applied migration is a
  validation error.
- `down()` exists on the interface, but the current runtime runner does not orchestrate
  rollbacks.

### Database prerequisites (extensions, types)

With startup migrations enabled, Katalyst runs migrations first, applies the schema policy
second, and runs `StartupHook`s third. Install extensions and custom types in a migration so
they exist when the schema policy creates tables that use them.

```kotlin
import io.github.darkryh.katalyst.migrations.KatalystMigration
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager

class EnableVector : KatalystMigration {
    override val id = "2024060101_enable_vector"

    override fun up() {
        TransactionManager.current().exec("CREATE EXTENSION IF NOT EXISTS vector")
    }
}
```

Declare the dependent Exposed table as a [`SchemaTable`](persistence.md#schema-only-tables)
and put both declarations in your scan packages. For example, once your Exposed
`vector` column type is defined:

```kotlin
object DocumentEmbeddings : UUIDTable("document_embeddings"), SchemaTable {
    val embedding = vector("embedding", 1536)
}
```

With `schema { createMissing() }`, a fresh database gets the extension from the migration and
the table from the schema policy. A `StartupHook` can use the table after both steps finish.

### When a migration needs a new table

Startup runs migrations before the boot schema policy. If a backfill needs a table or column
introduced in the same release, call `ensureSchema` before writing the data.

```kotlin
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager

class BackfillUserProfiles : KatalystMigration {
    override val id = "2024060102_backfill_user_profiles"

    override fun up() {
        ensureSchema(UserProfilesTable)
        TransactionManager.current().exec(
            "INSERT INTO user_profiles (user_id, display_name) SELECT id, name FROM users"
        )
    }
}
```

`ensureSchema` uses the current Exposed `Table` definitions. It creates missing schemas and
tables with their indexes and constraints, and adds missing columns and indexes that use those
columns. Existing columns retain their definitions. The result is the SQL executed, or an empty
list when everything is present. Use versioned SQL for migrations that need to reproduce the
exact schema of an earlier release.

### Atomicity

A transactional migration uses one Exposed transaction for its body, including `ensureSchema`,
and its migration history row. On PostgreSQL, a failure rolls back the DDL, the backfill, and
the history write. H2, MySQL, and MariaDB implicitly commit DDL, so a failed migration may leave
a table behind. The `ensureSchema` call is safe to rerun because it skips objects already
present. Keep data changes retryable if the migration itself spans implicit commits.

With `transactional = false`, `ensureSchema` opens and commits a transaction on the migration
database for the call unless one is already active there. The runner records success after
`up()` returns.

`ensureSchema` acts on the database of the runner that started the migration, in both modes, even
when a migration starts another runner on a different database. It finds that database from the
calling thread. To use it from another thread or dispatcher, capture the context in `up()` first:

```kotlin
override fun up() {
    val schema = migrationContext()
    runBlocking(Dispatchers.IO) { schema.ensureSchema(UserProfilesTable) }
}
```

Work on another thread cannot join the migration's transaction, so a context call there commits on
its own. Call `ensureSchema` on the migration thread when the DDL must roll back with the
migration. `ensureSchema` also builds indexes, unique constraints, foreign keys and (where the
engine can add them) CHECK constraints that are missing from tables that already exist, so
rerunning a migration that failed between adding a column and its constraint completes the work
instead of recording success. A constraint the existing rows violate fails the call.

## Enabling at startup

```kotlin
features {
    enableMigrations {
        runAtStartup = true
        schemaTable = "katalyst_schema_migrations"
        includeTags = setOf("prod")
        targetVersion = "2024060105"
    }
}
```

The lambda configures a `MigrationOptions`.

## MigrationOptions

| Field | Type | Default | Meaning |
|-------|------|---------|---------|
| `schemaTable` | `String` | `"katalyst_schema_migrations"` | History table name. |
| `runAtStartup` | `Boolean` | `true` | Run migrations during startup. Set `false` to defer to a CLI/CI job. |
| `includeTags` | `Set<String>` | empty | Allow-list; when non-empty, only migrations with a matching tag run. |
| `excludeTags` | `Set<String>` | empty | Deny-list; migrations with a matching tag are skipped. |
| `dryRun` | `Boolean` | `false` | Log what would run without touching the database or history. |
| `stopOnFailure` | `Boolean` | `true` | Stop on the first blocking failure; otherwise continue and log. |
| `baselineVersion` | `String?` | `null` | Mark every migration with id ≤ baseline as applied without running `up()`. |
| `targetVersion` | `String?` | `null` | Inclusive: include migrations with id ≤ target. |
| `scriptDirectory` | `Path` | `db/migrations` | Where generated migration scripts are written. |

## MigrationRunner

Construct from the active `DatabaseFactory` and a `MigrationOptions`. All inspection methods
are read-only and never create the history table or execute migrations.

```kotlin
val runner = MigrationRunner(databaseFactory, MigrationOptions(runAtStartup = false))
```

### status(migrations) → MigrationStatusReport

Reports migration state without changing anything. If the history table does not exist yet,
every eligible source migration is reported as pending.

```kotlin
val report = runner.status(discoveredMigrations)
report.pending        // not yet applied
report.applied        // already applied
report.baselined      // marked applied via baseline
report.filtered       // excluded by tags/target
report.unknownApplied // in history but not in source

if (!report.historyReadable) {
    error("Migration history unavailable: ${report.historyError}")
}

report.migrations.forEach { migration ->
    migration.checksumCode // checksum shipped by the registered migration, if present
    migration.checksumDb   // checksum stored in history, if present
}
```

`UNKNOWN_APPLIED` means a genuine database-only history row after source discovery has completed.
An unavailable database is instead reported with `historyReadable == false`; it is never converted
into pending or unknown-applied entries. The legacy `MigrationStatus.checksum` property remains for
compatibility, but new status consumers should use `checksumCode` and `checksumDb` because their
meaning does not change with state.

### validateMigrations(migrations) → MigrationValidationResult

```kotlin
val validation = runner.validateMigrations(discoveredMigrations)
if (!validation.valid) validation.errors.forEach(::println)
validation.throwIfInvalid()   // fail a CLI/CI task immediately
```

Validation checks: duplicate ids, duplicate version/id pairs, and checksum drift for applied
migrations.

### dryRun(migrations) → MigrationDryRunReport

```kotlin
val dryRun = runner.dryRun(discoveredMigrations)
dryRun.pending.forEach { println("Would run ${it.id}: ${it.description}") }
```

Validates first, then lists the migrations that would execute given the current tags, target,
and database history — without touching the database.

## Gradle/CLI boundary

The module exposes the runtime operations a future Gradle or CLI integration needs, but the
build-logic plugin does not yet provide `katalystMigrationStatus`, `katalystValidateMigrations`,
or `katalystMigrate` tasks, because it does not currently own application discovery or database
configuration loading.

## See also

- [Run database migrations](../how-to/run-migrations.md)
- [Persistence](persistence.md) — the schema migrations evolve.
