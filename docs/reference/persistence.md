# Persistence

Katalyst's persistence layer (`katalyst-persistence`) wraps Exposed 1.6.1 and HikariCP. You
define tables and repositories; Katalyst manages the connection pool, discovers your types,
and injects repositories. This page documents the public surface. For a task walkthrough, see
[Define tables and repositories](../how-to/define-tables-and-repositories.md).

Use the `org.jetbrains.exposed.v1.*` import set (the v1 JDBC API) throughout.

## Identifiable

Entities used with `Table` and `CrudRepository` must implement `Identifiable<Id>`. This is the
contract that tells the framework where the primary key lives, so it is part of both type
bounds — not optional.

```kotlin
interface Identifiable<Id> where Id : Any, Id : Comparable<Id> {
    val id: Id?
}
```

```kotlin
import io.github.darkryh.katalyst.repositories.Identifiable

data class AuthAccount(
    override val id: Long? = null,   // null before insert; save() uses this to insert vs update
    val email: String,
    val status: String = "active"
) : Identifiable<Long>
```

## Table

```kotlin
interface Table<Id, Entity : Identifiable<Id>> where Id : Any, Id : Comparable<Id> {
    val mapping: EntityMapping<Id, Entity>
}
```

A table is an Exposed `IdTable` (commonly `LongIdTable`) that also implements
`Table<Id, Entity>`. The `mapping` property tells Katalyst how to read rows and write inserts
and updates.

### mapping DSL

`mapping<Id, Entity> { … }` builds an `EntityMapping`. Inside the block:

| Call | Purpose |
|------|---------|
| `generatedId(column, property)` | Map an auto-generated primary key. |
| `field(column, property)` | Map a column to a property in both directions. |
| `reference(column, property)` | Map a foreign-key reference column. |
| `construct { … }` | Build an entity from a `MappedRow` (`this[column]`). |

```kotlin
object AuthAccountsTable : LongIdTable("auth_accounts"), Table<Long, AuthAccount> {
    val email = varchar("email", 150).uniqueIndex()
    val status = varchar("status", 32).default("active")

    override val mapping = mapping<Long, AuthAccount> {
        generatedId(id, AuthAccount::id)
        field(email, AuthAccount::email)
        field(status, AuthAccount::status)
        construct { AuthAccount(id = this[id], email = this[email], status = this[status]) }
    }
}
```

Mappings use raw ID values; the layer delegates to Exposed's typed setters internally, so you
do not wrap inserts/updates in `EntityID`. Custom query predicates that compare a reference
column directly may still need `EntityID`.

## CrudRepository

```kotlin
interface CrudRepository<Id, Entity : Identifiable<Id>> where Id : Any, Id : Comparable<Id> {
    val table: IdTable<Id>
    // inherited helpers: save (insert if id == null, else update),
    // findById, findAll, delete, map, …
}
```

### What `save()` does with a non-null id

`save()` inserts when `id` is null and updates otherwise. The interesting case is an update that
matches **no row**, and the answer depends on who owns the primary key:

- **`generatedId(...)`** — the database issued the id, so a non-null id can only have come from a
  row that once existed. If it is gone, the row was deleted, and `save()` raises
  `StaleEntityException` naming the table and id rather than re-inserting under that id. Silently
  recreating it would undo someone else's delete. Recover by re-reading the entity, or by saving
  with `id = null` if a new row is genuinely wanted.
- **`assignedId(...)`** — the caller owns the id and every insert arrives with one, so there is
  nothing suspicious about an update matching no row. `save()` inserts, giving create-or-update
  semantics.

Implement it and point `table` at your table. Repositories are discovered under scanned
packages and injected by type. Add custom queries with the Exposed DSL and `map(row)` to
convert results:

```kotlin
class AuthAccountRepository : CrudRepository<Long, AuthAccount> {
    override val table: LongIdTable = AuthAccountsTable

    fun findByEmail(email: String): AuthAccount? =
        AuthAccountsTable.selectAll().where { AuthAccountsTable.email eq email }
            .limit(1).firstOrNull()?.let(::map)
}
```

Supporting model types: `PageInfo`, `QueryFilter`, `SortOrder` (see [Identifiable](#identifiable)
for the entity contract).

## Query operators

The Exposed DSL operators used in `where { … }` clauses:

| Operator | Meaning | Example |
|----------|---------|---------|
| `eq` | Equals | `name eq "John"` |
| `neq` | Not equals | `status neq "disabled"` |
| `less`, `lessEq` | `<`, `<=` | `age less 18` |
| `greater`, `greaterEq` | `>`, `>=` | `score greater 100` |
| `inList` | `IN` | `status inList listOf("active", "pending")` |
| `notInList` | `NOT IN` | `status notInList listOf("deleted")` |
| `like` | `LIKE` | `email like "%@example.com"` |
| `isNull`, `isNotNull` | Null checks | `deletedAt.isNull()` |
| `between` | `BETWEEN` | `createdAt between (start to end)` |
| `and`, `or` | Combine conditions | `(a eq 1) and (b eq 2)` |

Common imports:

```kotlin
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
```

## SqlExecutor

A managed low-level JDBC API for bootstrap DDL and custom SQL that Exposed does not cover.
Inject it like any dependency.

```kotlin
interface SqlExecutor {
    fun executeUpdate(sql: String, params: List<Any?> = emptyList()): Int
    fun <T> query(sql: String, params: List<Any?> = emptyList(), map: (ResultSet) -> T): List<T>
    fun <T> queryOne(sql: String, params: List<Any?> = emptyList(), map: (ResultSet) -> T): T?
    fun executeBatch(statements: List<String>)
}
```

```kotlin
val affected = sqlExecutor.executeUpdate(
    "UPDATE auth_accounts SET status = ? WHERE id = ?",
    listOf("active", accountId)
)

val emails = sqlExecutor.query(
    "SELECT email FROM auth_accounts WHERE status = ?",
    listOf("active")
) { row -> row.getString("email") }
```

The injected executor belongs to the application's Exposed database and pool. An executor
created by a standalone factory follows the same rule for that factory's database.

- When the current Exposed transaction belongs to the executor's database instance, SQL runs
  on its connection and commits or rolls back with it.
- With a different database's current transaction or with no transaction, the call borrows
  a connection from the executor's pool. With JDBC auto-commit off, it commits on success
  or rolls back on failure before returning the connection. A later rollback on the other
  database leaves the executor's committed work intact.
- SQL statement and connection-block failures are wrapped in `SqlExecutionException`.

If you nest a transaction on B inside one on A, B is the current transaction. A's executor
borrows from A's pool until the B transaction returns control to A's transaction.

## Startup schema policies

Katalyst applies the schema policy after startup migrations to discovered mapped tables and
[schema-only tables](#schema-only-tables).

- `schema { createMissing() }` creates missing schemas, tables, and columns. It also creates
  indexes for new tables and indexes that cover newly added columns. Indexes, unique constraints,
  foreign keys and CHECK constraints missing from existing tables are added as well, so a run that
  failed part-way completes on the next start. Use this for local tests
  and disposable databases. Pass `createMissingColumns = false` for table-only creation.
- `schema { createMissingAndValidate(failOnPendingStatements = false) }` applies the same
  additive DDL and warns about remaining drift. Use it for long-lived development databases.
- `schema { validateOnStartup() }` reports missing and changed objects and fails startup when
  either requires migration SQL. This is the default and is recommended for CI and production
  after applying migrations.
- `schema { none() }` skips startup schema management for all tables.

Validation classifies differences using the model and the metadata available from the dialect
and its driver.

- **Missing** includes mapped tables, columns, indexes, foreign keys, primary keys, named
  CHECK constraints, and sequences the database lacks. PostgreSQL serial and identity columns
  are matched to the sequence owned by the column when available.
- **Changed** includes supported differences in column type, size or scale, nullability,
  database default, auto-increment, casing, and comments. Defaults on columns marked
  `databaseGenerated()` are ignored. Validation also compares foreign-key targets and rules,
  supported differences in the keys and uniqueness of a named index, and changed CHECK
  expressions on PostgreSQL.
- **Extra** includes database columns, indexes, and constraints on managed tables that the model
  does not describe, plus unmapped sequences in their schemas. PostgreSQL sequences owned by
  tables outside the model are excluded. Extras are ignored for drift and are never emitted as
  migration SQL. Katalyst logs one INFO line with their count and their qualified names at DEBUG.

The startup warning or failure lists up to 50 migration statements and qualifies the SQL for
schema-qualified tables. Enable DEBUG for
`io.github.darkryh.katalyst.di.config.SchemaDrift` to see the full list.

| Dialect | CHECK validation |
| --- | --- |
| PostgreSQL | Compares stored names and server-normalized expressions. A model CHECK found in the database with `NOT VALID` adds to the unvalidated count. The report supplies `VALIDATE CONSTRAINT` unless it already recommends replacing the CHECK. |
| MySQL and MariaDB | Compare CHECKs by name on versions that support altering CHECK constraints. Changes to the expression under the same name are outside validation. MariaDB's generated JSON checks are ignored unless modeled. |
| Other dialects | Compare CHECKs by name where Exposed supports altering CHECK constraints. |

On PostgreSQL, validation recreates matching model CHECKs on a temporary copy of the table within
a savepoint. PostgreSQL normalizes both definitions using its own casts, identifier rules, and
expression formatting. PostgreSQL stores identifiers up to 63 bytes by default, clipping names
at a whole character. Katalyst rolls back the savepoint to remove the copy and leaves the live
table and its data untouched. The validation role needs `TEMP` on the database for expression
comparison. If creating the copy or compiling a CHECK fails, Katalyst emits one WARN per affected
CHECK with the reason it was **not compared** and logs the exception at DEBUG. That outcome alone
does not fail startup. Exposed-generated numeric range CHECKs are compared when declared by the
model and omitted from extras otherwise.

### Identifiers, keys, indexes and sequences

- **Columns** match exactly by the name the database stores. On PostgreSQL a quoted `"Code"` is
  not the lowercase `code`, so a live `code` leaves `"Code"` missing. Other engines accept a
  case-only difference (H2 folds unquoted names to upper case, and MySQL and MariaDB column
  names ignore case). Schema and table names are matched literally: `_` and `%` are not
  wildcards, so `tenant_widgets` never borrows the columns of `tenantXwidgets`.
- **Primary keys** compare their ordered columns. `PRIMARY KEY (slug)` does not satisfy a model
  key on `id`, and `(a, b)` is not `(b, a)`. A different key is a changed object. The reported
  SQL drops and re-adds it (one `DROP PRIMARY KEY, ADD PRIMARY KEY` statement on MySQL and
  MariaDB, so AUTO_INCREMENT keys keep working). When foreign keys of other tables reference the
  key, the report adds a line naming them: drop those foreign keys first and re-create them after
  the new key exists. It does not rename an unchanged key.
- **Partial and expression indexes** on PostgreSQL compare their predicate and expressions the
  same way as CHECK constraints, through a probe on a temporary copy of the table. A same-named
  index with a different predicate or expression is changed, and an index the probe cannot
  compile is reported as **not compared** with one WARN. Other engines compare an index by
  name, columns, uniqueness and whether it is partial or expression-based. They cannot tell two
  predicates or two expressions apart, and MySQL and MariaDB CHECK expressions are likewise
  outside validation.
- **Generators** on PostgreSQL follow the sequence the column's default calls, whether or not
  the sequence is owned by the column. `DEFAULT nextval('billing.custom_seq')` is a working
  generator and is never reported missing. Converting a column that already holds keys to
  auto-increment reports a new sequence plus a `setval` statement that continues after the
  existing maximum. Apply all statements together, in order.
- **Referenced tables** outside the managed set are prerequisites. Katalyst never creates a
  table that nothing marked as part of the schema: a foreign key to an unmarked table that does
  not exist fails `createMissing()` and `ensureSchema` with a message naming the table, and
  validation reports it as an unresolved table reference. Create the prerequisite in a
  migration, mark it as a `SchemaTable`, or pass it to `ensureSchema` with the child. A
  prerequisite that exists is only referenced.

Validation also skips unmapped tables, changes to sequence settings, and name-only changes to
equivalent ordinary indexes.

### Schema-only tables

Implement `SchemaTable` on an Exposed table object when you use the Exposed DSL directly.

```kotlin
import io.github.darkryh.katalyst.core.persistence.SchemaTable
import org.jetbrains.exposed.v1.core.dao.id.UUIDTable

object PublicationTable : UUIDTable("publishing_service.publication"), SchemaTable {
    val title = varchar("title", 200)
}
```

Put the object under a package passed to `scanPackages` in the application or `scan` in
`katalystTestEnvironment`. The AOT linker discovers it with the mapped tables, and the selected
schema policy creates or validates both kinds together. Foreign keys between them are created
in dependency order. `none()` skips schema management for both. Schema-only tables have no entity
mapping or repository. Plain Exposed tables without either Katalyst table marker stay outside
discovery.

Before marking a table that already exists in a database, make its Kotlin definition match the
live table (types, nullability, defaults); otherwise the validating schema policies report it as
changed on first boot.

Tables that depend on an optional database capability (for example an extension that may be
missing) should not be marked; create their prerequisites in a migration, which runs before the
schema policy.

Keep SQL-only objects such as partial indexes, `DESC` indexes, and triggers in raw SQL. Use a
migration if it also owns the table, or an idempotent `StartupHook` for SQL objects that depend on
a table created by the schema policy. Drift validation ignores these unmanaged objects and
reports unmapped indexes as extras. For SQL objects a table needs before it can be created,
see [Database prerequisites](migrations.md#database-prerequisites-extensions-types).

## DatabaseFactory

`DatabaseFactory` owns a connection pool. Use `DatabaseFactory.create(config)` for standalone
tests and tools, and inject `SqlExecutor` for raw SQL in application code. The container also
provides the framework-owned factory when a migration needs its Exposed handle.

```kotlin
DatabaseFactory.create(config).use { factory ->
    transaction(factory.database) { exec("SELECT 1") }
}
```

| Public member | Purpose |
|---------------|---------|
| `create(config: DatabaseConfig)` | Open a standalone pool that the caller owns. |
| `database` | Get the Exposed handle for explicit transactions. |
| `createSqlExecutor()` | Get a managed `SqlExecutor` bound to this factory's `database` and pool. |
| `poolSnapshot()` | Read the current connection counts and closed state as a `DatabasePoolSnapshot`. |
| `close()` | Release the caller-owned pool and its Exposed registration. |

`@KatalystInternalApi` marks the framework's dedicated connection (`openDedicatedConnection`),
schema helpers (`createSchema`, `createTable`, `addMissingColumns`), shutdown drain (`quiesce`
and `DatabaseQuiesceResult`), and counters (`connectionTimeoutCount`, `liveDataSourceCount`).
For schema changes in a standalone fixture, use Exposed `SchemaUtils` inside a transaction.

## DatabaseConfig

The programmatic database configuration passed to `database(DatabaseConfig(...))` or built by
`database { fromConfiguration() }`.

| Field | Type | Notes |
|-------|------|-------|
| `url` | `String` | JDBC URL. |
| `driver` | `String` | JDBC driver class. |
| `username` | `String` | |
| `password` | `String` | |
| `maxPoolSize` | `Int` | Hikari max pool size. |
| `minIdleConnections` | `Int` | Hikari minimum idle. |
| `connectionTimeout` | `Long` (ms) | |
| `idleTimeout` | `Long` (ms) | |
| `maxLifetime` | `Long` (ms) | |
| `autoCommit` | `Boolean` | |
| `transactionIsolation` | `String` | Isolation level name. |

## Undo strategies

`katalyst-persistence` also ships an undo/compensation toolkit for reversible operations:
`UndoStrategy`, `UndoStrategyRegistry`, `SimpleUndoEngine`, `EnhancedUndoEngine`, the
built-in `InsertUndoStrategy` / `UpdateUndoStrategy` / `DeleteUndoStrategy` /
`APICallUndoStrategy`, and a `RetryPolicy`. These support building compensating actions for
workflow-style operations.

## See also

- [Define tables and repositories](../how-to/define-tables-and-repositories.md)
- [Transactions](transactions.md) — wrapping repository calls transactionally.
- [Migrations](migrations.md) — evolving the schema over time.

