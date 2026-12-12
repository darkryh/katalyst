package io.github.darkryh.katalyst.repositories

import io.github.darkryh.katalyst.core.persistence.EntityMapping
import io.github.darkryh.katalyst.core.persistence.Table
import io.github.darkryh.katalyst.core.persistence.WritableEntityMapping
import io.github.darkryh.katalyst.core.persistence.mapping
import io.github.darkryh.katalyst.database.DatabaseFactory
import io.github.darkryh.katalyst.repositories.model.PageInfo
import io.github.darkryh.katalyst.repositories.model.QueryFilter
import io.github.darkryh.katalyst.repositories.model.SortOrder
import io.github.darkryh.katalyst.testing.core.inMemoryDatabaseConfig
import kotlinx.coroutines.test.runTest
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.statements.BatchInsertStatement
import org.jetbrains.exposed.v1.core.statements.StatementContext
import org.jetbrains.exposed.v1.core.statements.StatementInterceptor
import org.jetbrains.exposed.v1.core.dao.id.IdTable
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.javatime.timestamp
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.time.Instant
import kotlin.test.*
import org.jetbrains.exposed.v1.core.Table as ExposedTable

/**
 * Comprehensive tests for CrudRepository interface.
 *
 * Tests cover:
 * - Basic CRUD operations (save, findById, findAll, delete, count)
 * - Pagination with QueryFilter
 * - Sorting (ascending/descending, by different columns)
 * - Edge cases (null handling, empty results, invalid IDs)
 * - Insert vs Update logic
 */
class CrudRepositoryTest {

    @Test
    fun `repository follows the caller's transaction for writes and reloads`() {
        DatabaseFactory.create(inMemoryDatabaseConfig()).use { a ->
            DatabaseFactory.create(inMemoryDatabaseConfig()).use { b ->
                val repository = object : CrudRepository<Long, TestUser> {
                    override val table = TestUsersTable
                    override val batchInsertOnSaveAll = true
                }
                transaction(a.database) { SchemaUtils.create(TestUsersTable) }
                transaction(b.database) { SchemaUtils.create(TestUsersTable) }
                transaction(a.database) {
                    repository.save(TestUser(name = "Alice", email = "a@example.test", age = 30))
                    transaction(b.database) {
                        val saved = repository.saveAll(listOf(
                            TestUser(name = "Bob", email = "b@example.test", age = 31),
                            TestUser(name = "Carol", email = "c@example.test", age = 32),
                        ))
                        assertEquals(listOf("Bob", "Carol"), saved.map { it.name })
                    }
                    assertEquals(listOf("Alice"), repository.findAll().map { it.name })
                }
                transaction(b.database) {
                    assertEquals(setOf("Bob", "Carol"), repository.findAll().map { it.name }.toSet())
                }
            }
        }
    }

    // Test entity
    data class TestUser(
        override val id: Long? = null,
        val name: String,
        val email: String,
        val age: Int,
        val active: Boolean = true
    ) : Identifiable<Long>

    // Test table definition
    object TestUsersTable : LongIdTable("test_users"), Table<Long, TestUser> {
        val name = varchar("name", 255)
        val email = varchar("email", 255)
        val age = integer("age")
        val active = bool("active").default(true)

        override val mapping = mapping<Long, TestUser> {
            generatedId(id, TestUser::id)
            field(name, TestUser::name)
            field(email, TestUser::email)
            field(age, TestUser::age)
            field(active, TestUser::active)

            construct {
                TestUser(
                    id = this[id],
                    name = this[name],
                    email = this[email],
                    age = this[age],
                    active = this[active]
                )
            }
        }
    }

    // Test repository implementation
    class TestUserRepository(
        private val db: Database,
        override val batchInsertOnSaveAll: Boolean = false,
    ) : CrudRepository<Long, TestUser> {
        override val table = TestUsersTable
        override fun map(row: ResultRow): TestUser = table.mapping.read(row)

        private fun <T> blockingTx(block: () -> T): T =
            transaction(db) { block() }

        private suspend fun <T> suspendedTx(block: suspend () -> T): T =
            suspendTransaction(db = db) { block() }

        override fun save(entity: TestUser): TestUser =
            blockingTx { super<CrudRepository>.save(entity) }

        override fun findById(id: Long): TestUser? =
            blockingTx { super<CrudRepository>.findById(id) }

        override fun findAll(): List<TestUser> =
            blockingTx { super<CrudRepository>.findAll() }

        override fun findAll(filter: QueryFilter): Pair<List<TestUser>, PageInfo> =
            blockingTx { super<CrudRepository>.findAll(filter) }

        override fun findPage(filter: QueryFilter): List<TestUser> =
            blockingTx { super<CrudRepository>.findPage(filter) }

        override suspend fun count(): Long =
            suspendedTx { super<CrudRepository>.count() }

        override suspend fun delete(id: Long) {
            suspendedTx { super<CrudRepository>.delete(id) }
        }
    }

    data class RenamedUser(
        override val id: Long? = null,
        val publicName: String,
        val loginEmail: String
    ) : Identifiable<Long>

    object RenamedUsersTable : LongIdTable("renamed_users"), Table<Long, RenamedUser> {
        val name = varchar("name", 255)
        val email = varchar("email", 255)

        override val mapping = mapping<Long, RenamedUser> {
            generatedId(id, RenamedUser::id)
            field(name, RenamedUser::publicName)
            field(email, RenamedUser::loginEmail)

            construct {
                RenamedUser(
                    id = this[id],
                    publicName = this[name],
                    loginEmail = this[email]
                )
            }
        }
    }

    class RenamedUserRepository(private val db: Database) : CrudRepository<Long, RenamedUser> {
        override val table = RenamedUsersTable

        private fun <T> blockingTx(block: () -> T): T =
            transaction(db) { block() }

        override fun save(entity: RenamedUser): RenamedUser =
            blockingTx { super<CrudRepository>.save(entity) }

        override fun findById(id: Long): RenamedUser? =
            blockingTx { super<CrudRepository>.findById(id) }
    }

    data class TestProfile(
        override val id: Long? = null,
        val ownerId: Long,
        val displayName: String
    ) : Identifiable<Long>

    object TestProfilesTable : LongIdTable("test_profiles"), Table<Long, TestProfile> {
        val ownerId = reference("owner_id", TestUsersTable)
        val displayName = varchar("display_name", 255)

        override val mapping = mapping<Long, TestProfile> {
            generatedId(id, TestProfile::id)
            reference(ownerId, TestProfile::ownerId)
            field(displayName, TestProfile::displayName)

            construct {
                TestProfile(
                    id = this[id],
                    ownerId = this[ownerId],
                    displayName = this[displayName]
                )
            }
        }
    }

    class TestProfileRepository(private val db: Database) : CrudRepository<Long, TestProfile> {
        override val table = TestProfilesTable

        private fun <T> blockingTx(block: () -> T): T =
            transaction(db) { block() }

        override fun save(entity: TestProfile): TestProfile =
            blockingTx { super<CrudRepository>.save(entity) }

        override fun findById(id: Long): TestProfile? =
            blockingTx { super<CrudRepository>.findById(id) }
    }

    data class MissingWriteBindingEntity(
        override val id: Long? = null,
        val requiredName: String
    ) : Identifiable<Long>

    object MissingWriteBindingTable : LongIdTable("missing_write_bindings"), Table<Long, MissingWriteBindingEntity> {
        val requiredName = varchar("required_name", 255)

        override val mapping = mapping<Long, MissingWriteBindingEntity> {
            generatedId(id, MissingWriteBindingEntity::id)

            construct {
                MissingWriteBindingEntity(
                    id = this[id],
                    requiredName = this[requiredName]
                )
            }
        }
    }

    class MissingWriteBindingRepository(private val db: Database) :
        CrudRepository<Long, MissingWriteBindingEntity> {
        override val table = MissingWriteBindingTable

        override fun save(entity: MissingWriteBindingEntity): MissingWriteBindingEntity =
            transaction(db) { super<CrudRepository>.save(entity) }
    }

    // ---- Entities/table used to prove mapping validation is cached per table ----

    data class CountingEntity(
        override val id: Long? = null,
        val name: String
    ) : Identifiable<Long>

    /**
     * Wraps a real [WritableEntityMapping], counting how many times [validate] is
     * invoked so tests can assert it only runs once per table rather than on every
     * save/insert/update call.
     */
    internal class CountingMapping<Id, Entity : Identifiable<Id>>(
        private val delegate: WritableEntityMapping<Id, Entity>
    ) : WritableEntityMapping<Id, Entity> where Id : Any, Id : Comparable<Id> {
        var validateCallCount: Int = 0
            private set

        override val idIsCallerAssigned: Boolean
            get() = delegate.idIsCallerAssigned

        override fun read(row: ResultRow): Entity = delegate.read(row)

        override fun validate(table: ExposedTable) {
            validateCallCount++
            delegate.validate(table)
        }

        override fun writeInsert(statement: UpdateBuilder<*>, entity: Entity) =
            delegate.writeInsert(statement, entity)

        override fun writeUpdate(statement: UpdateBuilder<*>, entity: Entity) =
            delegate.writeUpdate(statement, entity)
    }

    object CountingValidationTable : LongIdTable("counting_validation"), Table<Long, CountingEntity> {
        val name = varchar("name", 255)

        internal val countingMapping = CountingMapping(
            mapping<Long, CountingEntity> {
                generatedId(id, CountingEntity::id)
                field(name, CountingEntity::name)

                construct {
                    CountingEntity(id = this[id], name = this[name])
                }
            } as WritableEntityMapping<Long, CountingEntity>
        )

        override val mapping: EntityMapping<Long, CountingEntity> = countingMapping
    }

    class CountingValidationRepository(private val db: Database) : CrudRepository<Long, CountingEntity> {
        override val table = CountingValidationTable

        private fun <T> blockingTx(block: () -> T): T = transaction(db) { block() }

        override fun save(entity: CountingEntity): CountingEntity =
            blockingTx { super<CrudRepository>.save(entity) }
    }

    enum class AuditStatus {
        PENDING,
        SENT,
    }

    data class AuditRecord(
        override val id: Long? = null,
        val status: AuditStatus,
        val optionalStatus: AuditStatus?,
        val createdAt: Instant,
        val processedAt: Instant?,
    ) : Identifiable<Long>

    object AuditRecordsTable : LongIdTable("audit_records"), Table<Long, AuditRecord> {
        val status = varchar("status", 32)
        val optionalStatus = varchar("optional_status", 32).nullable()
        val createdAt = timestamp("created_at")
        val processedAt = timestamp("processed_at").nullable()

        override val mapping = mapping<Long, AuditRecord> {
            generatedId(id, AuditRecord::id)
            enumName(status, AuditRecord::status)
            nullableEnumName(optionalStatus, AuditRecord::optionalStatus)
            instant(createdAt, AuditRecord::createdAt)
            nullableInstant(processedAt, AuditRecord::processedAt)

            construct {
                AuditRecord(
                    id = this[id],
                    status = AuditStatus.valueOf(this[status]),
                    optionalStatus = this[optionalStatus]?.let(AuditStatus::valueOf),
                    createdAt = instant(createdAt),
                    processedAt = nullableInstant(processedAt),
                )
            }
        }
    }

    class AuditRecordRepository(private val db: Database) : CrudRepository<Long, AuditRecord> {
        override val table = AuditRecordsTable

        private fun <T> blockingTx(block: () -> T): T =
            transaction(db) { block() }

        override fun save(entity: AuditRecord): AuditRecord =
            blockingTx { super<CrudRepository>.save(entity) }

        override fun findById(id: Long): AuditRecord? =
            blockingTx { super<CrudRepository>.findById(id) }
    }

    // ---- Table whose primary keys are assigned by the application, not the database ----

    data class LicenseKey(
        override val id: String,
        val owner: String
    ) : Identifiable<String>

    object LicenseKeysTable : IdTable<String>("license_keys"), Table<String, LicenseKey> {
        override val id = varchar("id", 64).entityId()
        val owner = varchar("owner", 255)

        override val primaryKey = PrimaryKey(id)

        override val mapping = mapping<String, LicenseKey> {
            assignedId(id, LicenseKey::id)
            field(owner, LicenseKey::owner)

            construct {
                LicenseKey(id = this[id], owner = this[owner])
            }
        }
    }

    class LicenseKeyRepository(private val db: Database) : CrudRepository<String, LicenseKey> {
        override val table = LicenseKeysTable

        private fun <T> blockingTx(block: () -> T): T =
            transaction(db) { block() }

        override fun save(entity: LicenseKey): LicenseKey =
            blockingTx { super<CrudRepository>.save(entity) }

        override fun findById(id: String): LicenseKey? =
            blockingTx { super<CrudRepository>.findById(id) }

        override fun findAll(): List<LicenseKey> =
            blockingTx { super<CrudRepository>.findAll() }
    }

    // ---- Two distinct tables that share a table name, used to prove the ----
    // ---- validation cache is keyed by table identity and not by table name ----

    data class SharedNameEntity(
        override val id: Long? = null,
        val label: String
    ) : Identifiable<Long>

    object SharedNameValidTable : LongIdTable("shared_name_collision"), Table<Long, SharedNameEntity> {
        val label = varchar("label", 255)

        override val mapping = mapping<Long, SharedNameEntity> {
            generatedId(id, SharedNameEntity::id)
            field(label, SharedNameEntity::label)

            construct {
                SharedNameEntity(id = this[id], label = this[label])
            }
        }
    }

    /**
     * Same `tableName` as [SharedNameValidTable] but a deliberately broken mapping:
     * the non-null `label` column has no write binding.
     */
    object SharedNameBrokenTable : LongIdTable("shared_name_collision"), Table<Long, SharedNameEntity> {
        val label = varchar("label", 255)

        override val mapping = mapping<Long, SharedNameEntity> {
            generatedId(id, SharedNameEntity::id)
            // `label` deliberately left unbound

            construct {
                SharedNameEntity(id = this[id], label = this[label])
            }
        }
    }

    class SharedNameValidRepository(private val db: Database) : CrudRepository<Long, SharedNameEntity> {
        override val table = SharedNameValidTable

        override fun save(entity: SharedNameEntity): SharedNameEntity =
            transaction(db) { super<CrudRepository>.save(entity) }
    }

    class SharedNameBrokenRepository(private val db: Database) : CrudRepository<Long, SharedNameEntity> {
        override val table = SharedNameBrokenTable

        override fun save(entity: SharedNameEntity): SharedNameEntity =
            transaction(db) { super<CrudRepository>.save(entity) }
    }

    private lateinit var databaseFactory: DatabaseFactory
    private lateinit var database: Database
    private lateinit var repository: TestUserRepository

    @BeforeTest
    fun setup() {
        databaseFactory = DatabaseFactory.create(inMemoryDatabaseConfig())
        database = databaseFactory.database
        transaction(database) {
            SchemaUtils.create(TestUsersTable)
        }
        repository = TestUserRepository(database)
    }

    @AfterTest
    fun cleanup() {
        transaction(database) {
            SchemaUtils.drop(TestUsersTable)
        }
        databaseFactory.close()
    }

    // ========== BASIC CRUD OPERATIONS ==========

    @Test
    fun `save should persist new entity and return with generated ID`() = runTest {
        // Given
        val user = TestUser(name = "Alice", email = "alice@example.com", age = 30)

        // When
        val saved = repository.save(user)

        // Then
        assertNotNull(saved.id, "Saved entity should have generated ID")
        assertEquals("Alice", saved.name)
        assertEquals("alice@example.com", saved.email)
        assertEquals(30, saved.age)
        assertTrue(saved.active)
    }

    @Test
    fun `save should update existing entity when ID is provided`() = runTest {
        // Given
        val user = repository.save(TestUser(name = "Bob", email = "bob@example.com", age = 25))
        val userId = user.id!!

        // When
        val updated = repository.save(user.copy(name = "Bobby", age = 26))

        // Then
        assertEquals(userId, updated.id, "ID should remain the same")
        assertEquals("Bobby", updated.name)
        assertEquals(26, updated.age)

        // Verify only one record exists
        val all = repository.findAll()
        assertEquals(1, all.size)
    }

    @Test
    fun `saveAll should persist every entity and return them with generated IDs`() = runTest {
        // Given
        val users = listOf(
            TestUser(name = "Alice", email = "alice@example.com", age = 30),
            TestUser(name = "Bob", email = "bob@example.com", age = 25),
            TestUser(name = "Carol", email = "carol@example.com", age = 41),
        )

        // When
        val saved = repository.saveAll(users)

        // Then
        assertEquals(3, saved.size)
        assertTrue(saved.all { it.id != null }, "every saved entity should have a generated ID")
        assertEquals(listOf("Alice", "Bob", "Carol"), saved.map { it.name })
        assertEquals(3, repository.findAll().size)
    }

    private data class IdOnly(override val id: Long? = null) : Identifiable<Long>

    private object IdOnlyTable : LongIdTable("id_only"), Table<Long, IdOnly> {
        override val mapping = mapping<Long, IdOnly> {
            generatedId(id, IdOnly::id)
            construct { IdOnly(this[id]) }
        }
    }

    @Test
    fun `save maps a complete insert result without another read`() {
        val repo = object : CrudRepository<Long, IdOnly> {
            override val table = IdOnlyTable

            override fun findById(id: Long): IdOnly? =
                error("The generated ID was already returned by the insert")
        }
        transaction(database) {
            SchemaUtils.create(IdOnlyTable)
            val saved = repo.save(IdOnly())
            assertEquals(IdOnlyTable.selectAll().single()[IdOnlyTable.id].value, saved.id)
        }
    }

    @Test
    fun `saveAll calls overridden save for every entity unless batching is enabled`() {
        val calls = mutableListOf<String>()
        val repo = object : CrudRepository<Long, TestUser> {
            override val table = TestUsersTable
            override fun save(entity: TestUser): TestUser {
                calls += entity.name
                return super.save(entity.copy(name = entity.name.trim()))
            }
        }
        val input = listOf(
            TestUser(name = " first ", email = "first@example.com", age = 2),
            TestUser(name = " second ", email = "second@example.com", age = 3),
        )
        transaction(database) {
            assertTrue(db.dialect.supportsMultipleGeneratedKeys)
            assertEquals(listOf("first", "second"), repo.saveAll(input).map { it.name })
        }
        assertEquals(input.map { it.name }, calls)
    }

    @Test
    fun `saveAll preserves mixed insert and update order with generated results`() {
        val config = inMemoryDatabaseConfig()
        DatabaseFactory.create(config).use { factory ->
            val repo = TestUserRepository(factory.database, batchInsertOnSaveAll = true)
            transaction(factory.database) {
                SchemaUtils.create(TestUsersTable)
                assertTrue(db.dialect.supportsMultipleGeneratedKeys)
                val existing = repo.save(TestUser(name = "old", email = "old@example.com", age = 1))
                val input = listOf(
                    TestUser(name = "first", email = "first@example.com", age = 2),
                    TestUser(name = "second", email = "second@example.com", age = 3),
                    existing.copy(name = "updated"),
                    TestUser(name = "third", email = "third@example.com", age = 4),
                    TestUser(name = "fourth", email = "fourth@example.com", age = 5),
                )

                val batches = mutableListOf<BatchInsertStatement>()
                val observer = object : StatementInterceptor {
                    override fun beforeExecution(transaction: Transaction, context: StatementContext) {
                        (context.statement as? BatchInsertStatement)?.let(batches::add)
                    }
                }
                registerInterceptor(observer)
                val saved = repo.saveAll(input)
                unregisterInterceptor(observer)
                assertEquals(2, batches.distinct().size)
                assertTrue(batches.all { it.shouldReturnGeneratedValues })
                assertEquals(input.map { it.name }, saved.map { it.name })
                assertEquals(existing.id, saved[2].id)
                assertEquals(5, saved.map { it.id }.distinct().size)
                assertEquals(saved, saved.map { repo.findById(requireNotNull(it.id)) })
            }
        }
    }

    @Test
    fun `saveAll on empty list returns empty and persists nothing`() = runTest {
        val saved = repository.saveAll(emptyList())
        assertTrue(saved.isEmpty())
        assertEquals(0, repository.findAll().size)
    }

    // ========== SAVE OF A ROW THAT NO LONGER EXISTS ==========

    @Test
    fun `save should not resurrect a row that was deleted`() = runTest {
        // Given - a row that another actor deleted while this entity was still in memory
        val saved = repository.save(TestUser(name = "Ann", email = "ann@example.com", age = 30))
        val deletedId = saved.id!!
        repository.delete(deletedId)

        // When - the stale copy is saved again
        val failure = assertFailsWith<StaleEntityException> {
            repository.save(saved.copy(name = "Ann Updated"))
        }

        // Then - the delete stands and the caller is told why
        assertEquals("test_users", failure.tableName)
        assertEquals(deletedId, failure.id)
        assertTrue(
            failure.message.orEmpty().contains("test_users") &&
                failure.message.orEmpty().contains(deletedId.toString()),
            "message must name the table and the id, was: ${failure.message}"
        )
        assertNull(repository.findById(deletedId), "deleted row must stay deleted")
        assertEquals(0L, repository.count())
    }

    @Test
    fun `save should reject a generated id that was never persisted`() = runTest {
        // When
        val failure = assertFailsWith<StaleEntityException> {
            repository.save(TestUser(id = 4_242L, name = "Ghost", email = "ghost@example.com", age = 1))
        }

        // Then - nothing was written under the caller-supplied key
        assertEquals(4_242L, failure.id)
        assertEquals(0L, repository.count())
        assertNull(repository.findById(4_242L))
    }

    @Test
    fun `save should still insert then update when the mapping assigns ids itself`() = runTest {
        val telemetryBefore = RepositoryTelemetry.counts()
        // Regression guard: for `assignedId(...)` mappings a non-null id says nothing about
        // whether the row exists, so save() must keep its create-or-update semantics.
        transaction(database) {
            SchemaUtils.create(LicenseKeysTable)
        }
        try {
            val licenses = LicenseKeyRepository(database)

            // Insert - the row does not exist yet even though the id is non-null
            val inserted = licenses.save(LicenseKey(id = "KEY-1", owner = "Ann"))
            assertEquals("KEY-1", inserted.id)
            assertEquals("Ann", inserted.owner)

            // Update - same key, new owner, still a single row
            val updated = licenses.save(LicenseKey(id = "KEY-1", owner = "Bob"))
            assertEquals("KEY-1", updated.id)
            assertEquals("Bob", updated.owner)
            assertEquals(1, licenses.findAll().size)
        } finally {
            transaction(database) {
                SchemaUtils.drop(LicenseKeysTable)
            }
        }
        val telemetryAfter = RepositoryTelemetry.counts()
        assertEquals(1L, telemetryAfter.fallbacks - telemetryBefore.fallbacks)
        assertEquals(2L, telemetryAfter.updates - telemetryBefore.updates)
        assertEquals(1L, telemetryAfter.inserts - telemetryBefore.inserts)
    }

    @Test
    fun `mapping validation cache must not be shared by tables that only share a name`() = runTest {
        // Exposed's Table.equals/hashCode compare only `tableName`, so an equality-keyed
        // cache would let the second table skip validation entirely.
        transaction(database) {
            SchemaUtils.create(SharedNameValidTable)
        }
        try {
            SharedNameValidRepository(database).save(SharedNameEntity(label = "ok"))

            val failure = assertFailsWith<IllegalArgumentException> {
                SharedNameBrokenRepository(database).save(SharedNameEntity(label = "broken"))
            }

            assertTrue(
                failure.message.orEmpty().contains("missing required write bindings") &&
                    failure.message.orEmpty().contains("label"),
                "broken mapping must fail validation, was: ${failure.message}"
            )
        } finally {
            transaction(database) {
                SchemaUtils.drop(SharedNameValidTable)
            }
        }
    }

    @Test
    fun `mapping should allow entity property names to differ from table column names`() = runTest {
        transaction(database) {
            SchemaUtils.create(RenamedUsersTable)
        }
        try {
            val renamedRepository = RenamedUserRepository(database)

            val saved = renamedRepository.save(
                RenamedUser(publicName = "Visible Name", loginEmail = "renamed@example.com")
            )
            val found = renamedRepository.findById(saved.id!!)

            assertNotNull(found)
            assertEquals("Visible Name", found.publicName)
            assertEquals("renamed@example.com", found.loginEmail)
        } finally {
            transaction(database) {
                SchemaUtils.drop(RenamedUsersTable)
            }
        }
    }

    @Test
    fun `mapping should read and write foreign keys as raw ids`() = runTest {
        transaction(database) {
            SchemaUtils.create(TestProfilesTable)
        }
        try {
            val user = repository.save(TestUser(name = "Owner", email = "owner@example.com", age = 40))
            val profileRepository = TestProfileRepository(database)

            val saved = profileRepository.save(
                TestProfile(ownerId = user.id!!, displayName = "Owner Profile")
            )
            val found = profileRepository.findById(saved.id!!)

            assertNotNull(found)
            assertEquals(user.id, found.ownerId)
            assertEquals("Owner Profile", found.displayName)
        } finally {
            transaction(database) {
                SchemaUtils.drop(TestProfilesTable)
            }
        }
    }

    @Test
    fun `mapping validation should fail when a required writable column is missing`() = runTest {
        transaction(database) {
            SchemaUtils.create(MissingWriteBindingTable)
        }
        try {
            val brokenRepository = MissingWriteBindingRepository(database)

            val failure = assertFailsWith<IllegalArgumentException> {
                brokenRepository.save(MissingWriteBindingEntity(requiredName = "missing"))
            }

            assertTrue(failure.message.orEmpty().contains("required_name"))
        } finally {
            transaction(database) {
                SchemaUtils.drop(MissingWriteBindingTable)
            }
        }
    }

    @Test
    fun `mapping validation failure should not be cached as valid on subsequent calls`() = runTest {
        val telemetryBefore = RepositoryTelemetry.counts()
        // A bad mapping must keep failing loudly every time - caching validation only
        // makes sense for mappings that actually passed.
        transaction(database) {
            SchemaUtils.create(MissingWriteBindingTable)
        }
        try {
            val brokenRepository = MissingWriteBindingRepository(database)

            assertFailsWith<IllegalArgumentException> {
                brokenRepository.save(MissingWriteBindingEntity(requiredName = "first"))
            }
            assertFailsWith<IllegalArgumentException> {
                brokenRepository.save(MissingWriteBindingEntity(requiredName = "second"))
            }
        } finally {
            transaction(database) {
                SchemaUtils.drop(MissingWriteBindingTable)
            }
        }
        assertEquals(2L, RepositoryTelemetry.counts().invalidMappings - telemetryBefore.invalidMappings)
    }

    @Test
    fun `mapping validation should run once per table and not on every save`() = runTest {
        transaction(database) {
            SchemaUtils.create(CountingValidationTable)
        }
        try {
            val repo = CountingValidationRepository(database)

            repo.save(CountingEntity(name = "first"))
            repo.save(CountingEntity(name = "second"))
            repo.save(CountingEntity(name = "third"))

            // Three inserts happened...
            val count = transaction(database) { CountingValidationTable.selectAll().count() }
            assertEquals(3, count)
            // ...but validation only ran once for the table, not once per save.
            assertEquals(1, CountingValidationTable.countingMapping.validateCallCount)
        } finally {
            transaction(database) {
                SchemaUtils.drop(CountingValidationTable)
            }
        }
    }

    @Test
    fun `mapping should read and write enum names and instants`() = runTest {
        transaction(database) {
            SchemaUtils.create(AuditRecordsTable)
        }
        try {
            val auditRepository = AuditRecordRepository(database)
            val createdAt = Instant.parse("2026-06-17T10:15:30Z")
            val processedAt = Instant.parse("2026-06-17T10:16:30Z")

            val saved = auditRepository.save(
                AuditRecord(
                    status = AuditStatus.PENDING,
                    optionalStatus = AuditStatus.SENT,
                    createdAt = createdAt,
                    processedAt = processedAt,
                )
            )
            val updated = auditRepository.save(
                saved.copy(
                    status = AuditStatus.SENT,
                    optionalStatus = null,
                    processedAt = null,
                )
            )
            val found = auditRepository.findById(updated.id!!)

            assertNotNull(found)
            assertEquals(AuditStatus.SENT, found.status)
            assertNull(found.optionalStatus)
            assertEquals(createdAt, found.createdAt)
            assertNull(found.processedAt)
        } finally {
            transaction(database) {
                SchemaUtils.drop(AuditRecordsTable)
            }
        }
    }

    @Test
    fun `findById should return entity when exists`() = runTest {
        // Given
        val saved = repository.save(TestUser(name = "Charlie", email = "charlie@example.com", age = 35))

        // When
        val found = repository.findById(saved.id!!)

        // Then
        assertNotNull(found)
        assertEquals(saved.id, found.id)
        assertEquals("Charlie", found.name)
        assertEquals("charlie@example.com", found.email)
    }

    @Test
    fun `findById should return null when entity does not exist`() = runTest {
        // When
        val found = repository.findById(999L)

        // Then
        assertNull(found)
    }

    @Test
    fun `findAll should return all entities ordered by ID descending`() = runTest {
        // Given
        repository.save(TestUser(name = "User1", email = "user1@example.com", age = 20))
        repository.save(TestUser(name = "User2", email = "user2@example.com", age = 30))
        repository.save(TestUser(name = "User3", email = "user3@example.com", age = 40))

        // When
        val all = repository.findAll()

        // Then
        assertEquals(3, all.size)
        // Should be ordered by ID DESC (most recent first)
        assertTrue(all[0].id!! > all[1].id!!)
        assertTrue(all[1].id!! > all[2].id!!)
    }

    @Test
    fun `findAll should return empty list when table is empty`() = runTest {
        // When
        val all = repository.findAll()

        // Then
        assertEquals(0, all.size)
    }

    @Test
    fun `count should return correct number of entities`() = runTest {
        // Given
        repository.save(TestUser(name = "User1", email = "user1@example.com", age = 20))
        repository.save(TestUser(name = "User2", email = "user2@example.com", age = 30))
        repository.save(TestUser(name = "User3", email = "user3@example.com", age = 40))

        // When
        val count = repository.count()

        // Then
        assertEquals(3, count)
    }

    @Test
    fun `count should return 0 when table is empty`() = runTest {
        // When
        val count = repository.count()

        // Then
        assertEquals(0, count)
    }

    @Test
    fun `delete should remove entity by ID`() = runTest {
        // Given
        val saved = repository.save(TestUser(name = "ToDelete", email = "delete@example.com", age = 50))
        val id = saved.id!!

        // When
        repository.delete(id)

        // Then
        val found = repository.findById(id)
        assertNull(found)
        assertEquals(0, repository.count())
    }

    @Test
    fun `delete should not throw when entity does not exist`() = runTest {
        // When/Then - should not throw
        repository.delete(999L)

        // Verify no side effects
        assertEquals(0, repository.count())
    }

    // ========== PAGINATION TESTS ==========

    @Test
    fun `findAll with pagination should return correct subset`() = runTest {
        // Given
        repeat(10) { i ->
            repository.save(TestUser(name = "User$i", email = "user$i@example.com", age = 20 + i))
        }

        // When
        val filter = QueryFilter(limit = 3, offset = 0)
        val (results, pageInfo) = repository.findAll(filter)

        // Then
        assertEquals(3, results.size)
        assertEquals(3, pageInfo.limit)
        assertEquals(0, pageInfo.offset)
        assertEquals(10, pageInfo.total)
        assertEquals(1, pageInfo.currentPage)
        assertEquals(4, pageInfo.totalPages)
        assertTrue(pageInfo.hasNextPage)
    }

    @Test
    fun `findAll with pagination should handle second page`() = runTest {
        // Given
        repeat(10) { i ->
            repository.save(TestUser(name = "User$i", email = "user$i@example.com", age = 20 + i))
        }

        // When
        val filter = QueryFilter(limit = 3, offset = 3)
        val (results, pageInfo) = repository.findAll(filter)

        // Then
        assertEquals(3, results.size)
        assertEquals(2, pageInfo.currentPage)
        assertTrue(pageInfo.hasNextPage)
    }

    @Test
    fun `findAll with pagination should handle last page`() = runTest {
        // Given
        repeat(10) { i ->
            repository.save(TestUser(name = "User$i", email = "user$i@example.com", age = 20 + i))
        }

        // When
        val filter = QueryFilter(limit = 3, offset = 9)
        val (results, pageInfo) = repository.findAll(filter)

        // Then
        assertEquals(1, results.size)
        assertEquals(4, pageInfo.currentPage)
        assertFalse(pageInfo.hasNextPage)
    }

    @Test
    fun `findAll with pagination beyond total should return empty list`() = runTest {
        // Given
        repository.save(TestUser(name = "User1", email = "user1@example.com", age = 20))

        // When
        val filter = QueryFilter(limit = 10, offset = 100)
        val (results, pageInfo) = repository.findAll(filter)

        // Then
        assertEquals(0, results.size)
        assertEquals(1, pageInfo.total)
    }

    // ========== SORTING TESTS ==========

    @Test
    fun `findAll should sort by name ascending`() = runTest {
        // Given
        repository.save(TestUser(name = "Charlie", email = "charlie@example.com", age = 30))
        repository.save(TestUser(name = "Alice", email = "alice@example.com", age = 25))
        repository.save(TestUser(name = "Bob", email = "bob@example.com", age = 35))

        // When
        val filter = QueryFilter(sortBy = "name", sortOrder = SortOrder.ASCENDING)
        val (results, _) = repository.findAll(filter)

        // Then
        assertEquals(3, results.size)
        assertEquals("Alice", results[0].name)
        assertEquals("Bob", results[1].name)
        assertEquals("Charlie", results[2].name)
    }

    @Test
    fun `findAll should sort by name descending`() = runTest {
        // Given
        repository.save(TestUser(name = "Charlie", email = "charlie@example.com", age = 30))
        repository.save(TestUser(name = "Alice", email = "alice@example.com", age = 25))
        repository.save(TestUser(name = "Bob", email = "bob@example.com", age = 35))

        // When
        val filter = QueryFilter(sortBy = "name", sortOrder = SortOrder.DESCENDING)
        val (results, _) = repository.findAll(filter)

        // Then
        assertEquals(3, results.size)
        assertEquals("Charlie", results[0].name)
        assertEquals("Bob", results[1].name)
        assertEquals("Alice", results[2].name)
    }

    @Test
    fun `findAll should sort by age ascending`() = runTest {
        // Given
        repository.save(TestUser(name = "Charlie", email = "charlie@example.com", age = 30))
        repository.save(TestUser(name = "Alice", email = "alice@example.com", age = 20))
        repository.save(TestUser(name = "Bob", email = "bob@example.com", age = 40))

        // When
        val filter = QueryFilter(sortBy = "age", sortOrder = SortOrder.ASCENDING)
        val (results, _) = repository.findAll(filter)

        // Then
        assertEquals(3, results.size)
        assertEquals(20, results[0].age)
        assertEquals(30, results[1].age)
        assertEquals(40, results[2].age)
    }

    @Test
    fun `findAll should sort by email descending`() = runTest {
        // Given
        repository.save(TestUser(name = "User1", email = "aaa@example.com", age = 20))
        repository.save(TestUser(name = "User2", email = "ccc@example.com", age = 30))
        repository.save(TestUser(name = "User3", email = "bbb@example.com", age = 40))

        // When
        val filter = QueryFilter(sortBy = "email", sortOrder = SortOrder.DESCENDING)
        val (results, _) = repository.findAll(filter)

        // Then
        assertEquals(3, results.size)
        assertEquals("ccc@example.com", results[0].email)
        assertEquals("bbb@example.com", results[1].email)
        assertEquals("aaa@example.com", results[2].email)
    }

    @Test
    fun `findAll should use default ID sort when sortBy is null`() = runTest {
        // Given
        val user1 = repository.save(TestUser(name = "First", email = "first@example.com", age = 20))
        val user2 = repository.save(TestUser(name = "Second", email = "second@example.com", age = 30))

        // When
        val filter = QueryFilter(sortBy = null, sortOrder = SortOrder.DESCENDING)
        val (results, _) = repository.findAll(filter)

        // Then
        assertEquals(2, results.size)
        // Should be sorted by ID DESC (default)
        assertEquals(user2.id, results[0].id)
        assertEquals(user1.id, results[1].id)
    }

    @Test
    fun `pagination rejects unknown sort columns`() = runTest {
        val error = assertFailsWith<IllegalArgumentException> {
            repository.findPage(QueryFilter(sortBy = "nonexistent_column"))
        }
        assertTrue(error.message.orEmpty().contains("nonexistent_column"))
    }

    @Test
    fun `count-free pages use id to break sort ties`() = runTest {
        val first = repository.save(TestUser(name = "same", email = "a@example.com", age = 20))
        val second = repository.save(TestUser(name = "same", email = "b@example.com", age = 20))
        val filter = QueryFilter(sortBy = "name")
        assertEquals(listOf(first.id, second.id), repository.findPage(filter).map { it.id })
        assertEquals(2L, repository.findAll(filter).second.totalLong)
    }

    // ========== COMBINED PAGINATION + SORTING TESTS ==========

    @Test
    fun `findAll should combine pagination and sorting`() = runTest {
        // Given
        repository.save(TestUser(name = "Eve", email = "eve@example.com", age = 50))
        repository.save(TestUser(name = "Alice", email = "alice@example.com", age = 20))
        repository.save(TestUser(name = "Charlie", email = "charlie@example.com", age = 30))
        repository.save(TestUser(name = "Bob", email = "bob@example.com", age = 25))
        repository.save(TestUser(name = "Diana", email = "diana@example.com", age = 40))

        // When
        val filter = QueryFilter(
            limit = 2,
            offset = 1,
            sortBy = "age",
            sortOrder = SortOrder.ASCENDING
        )
        val (results, pageInfo) = repository.findAll(filter)

        // Then
        assertEquals(2, results.size)
        // Sorted by age: 20, 25, 30, 40, 50
        // Offset 1, Limit 2: should return age 25 and 30
        assertEquals(25, results[0].age)
        assertEquals(30, results[1].age)
        assertEquals(5, pageInfo.total)
    }

    // ========== BATCH OPERATIONS TESTS ==========

    @Test
    fun `save should handle multiple entities correctly`() = runTest {
        // Given/When
        val user1 = repository.save(TestUser(name = "User1", email = "user1@example.com", age = 20))
        val user2 = repository.save(TestUser(name = "User2", email = "user2@example.com", age = 30))
        val user3 = repository.save(TestUser(name = "User3", email = "user3@example.com", age = 40))

        // Then
        assertNotEquals(user1.id, user2.id)
        assertNotEquals(user2.id, user3.id)
        assertNotEquals(user1.id, user3.id)
        assertEquals(3, repository.count())
    }

    @Test
    fun `delete should handle multiple entities correctly`() = runTest {
        // Given
        val user1 = repository.save(TestUser(name = "User1", email = "user1@example.com", age = 20))
        val user2 = repository.save(TestUser(name = "User2", email = "user2@example.com", age = 30))
        val user3 = repository.save(TestUser(name = "User3", email = "user3@example.com", age = 40))

        // When
        repository.delete(user1.id!!)
        repository.delete(user3.id!!)

        // Then
        assertEquals(1, repository.count())
        assertNull(repository.findById(user1.id))
        assertNotNull(repository.findById(user2.id!!))
        assertNull(repository.findById(user3.id))
    }

    // ========== EDGE CASES TESTS ==========

    @Test
    fun `save should handle entity with all fields set`() = runTest {
        // Given
        val user = TestUser(
            id = null,
            name = "CompleteUser",
            email = "complete@example.com",
            age = 99,
            active = false
        )

        // When
        val saved = repository.save(user)

        // Then
        assertNotNull(saved.id)
        assertEquals("CompleteUser", saved.name)
        assertEquals("complete@example.com", saved.email)
        assertEquals(99, saved.age)
        assertFalse(saved.active)
    }

    @Test
    fun `save should handle entity with default active value`() = runTest {
        // Given
        val user = TestUser(name = "DefaultUser", email = "default@example.com", age = 25)

        // When
        val saved = repository.save(user)

        // Then
        assertTrue(saved.active, "Default active should be true")
    }

    @Test
    fun `findAll should handle large dataset pagination`() = runTest {
        // Given - Create 100 users
        repeat(100) { i ->
            repository.save(TestUser(name = "User$i", email = "user$i@example.com", age = i))
        }

        // When
        val filter = QueryFilter(limit = 10, offset = 50)
        val (results, pageInfo) = repository.findAll(filter)

        // Then
        assertEquals(10, results.size)
        assertEquals(100, pageInfo.total)
        assertEquals(10, pageInfo.totalPages)
        assertEquals(6, pageInfo.currentPage)
    }

    @Test
    fun `count should be consistent with findAll total`() = runTest {
        // Given
        repeat(15) { i ->
            repository.save(TestUser(name = "User$i", email = "user$i@example.com", age = i))
        }

        // When
        val count = repository.count()
        val (_, pageInfo) = repository.findAll(QueryFilter())

        // Then
        assertEquals(count, pageInfo.total.toLong())
    }

    @Test
    fun `findAll with sorting should handle duplicate values`() = runTest {
        // Given - Multiple users with same age
        repository.save(TestUser(name = "Alice", email = "alice@example.com", age = 30))
        repository.save(TestUser(name = "Bob", email = "bob@example.com", age = 30))
        repository.save(TestUser(name = "Charlie", email = "charlie@example.com", age = 30))

        // When
        val filter = QueryFilter(sortBy = "age", sortOrder = SortOrder.ASCENDING)
        val (results, _) = repository.findAll(filter)

        // Then
        assertEquals(3, results.size)
        // All should have same age
        assertTrue(results.all { it.age == 30 })
    }

    @Test
    fun `update should preserve other fields when updating specific fields`() = runTest {
        // Given
        val original = repository.save(
            TestUser(name = "Original", email = "original@example.com", age = 25, active = true)
        )

        // When - Update only name and age
        val updated = repository.save(original.copy(name = "Updated", age = 26))

        // Then
        assertEquals(original.id, updated.id)
        assertEquals("Updated", updated.name)
        assertEquals(26, updated.age)
        assertEquals("original@example.com", updated.email) // Should be preserved
        assertTrue(updated.active) // Should be preserved
    }
}
