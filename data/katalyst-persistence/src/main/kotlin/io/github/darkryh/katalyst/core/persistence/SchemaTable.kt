package io.github.darkryh.katalyst.core.persistence

/**
 * Marks a plain Exposed table whose schema Katalyst manages: it is discovered from
 * `scanPackages` and created/validated by the schema policy like any Katalyst table,
 * but it has no entity mapping and gets no repository.
 *
 * ```kotlin
 * object PublicationTable : UUIDTable("publishing_service.publication"), SchemaTable
 * ```
 *
 * Before marking a table that already exists in a database, make its Kotlin definition match the
 * live table (types, nullability, defaults); otherwise the validating schema policies report it as
 * changed on first boot.
 *
 * Tables that depend on an optional database capability (for example an extension that may be
 * missing) should not be marked; create their prerequisites in a migration, which runs before the
 * schema policy.
 */
interface SchemaTable
