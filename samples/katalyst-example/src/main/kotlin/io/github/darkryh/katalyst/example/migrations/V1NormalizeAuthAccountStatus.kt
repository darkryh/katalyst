package io.github.darkryh.katalyst.example.migrations

import io.github.darkryh.katalyst.database.DatabaseFactory
import io.github.darkryh.katalyst.example.infra.database.tables.AuthAccountsTable
import io.github.darkryh.katalyst.migrations.sql.SqlMigration
import org.jetbrains.exposed.v1.jdbc.exists
import org.jetbrains.exposed.v1.jdbc.transactions.transaction

/**
 * Migration that backfills auth_accounts.status based on last login.
 */
class V1NormalizeAuthAccountStatus(
    private val databaseFactory: DatabaseFactory
) : SqlMigration() {

    override val id: String = "1_normalize_auth_account_status"
    override val description: String = "Mark accounts with no login history as disabled"
    override val tags: Set<String> = setOf("data-fix")

    private val statement = """
        UPDATE ${AuthAccountsTable.tableName}
        SET status = CASE
            WHEN last_login_at_millis IS NULL THEN 'disabled'
            ELSE 'active'
        END
    """.trimIndent()

    override fun statements(): List<String> = listOf(statement)

    // Old sample databases recorded the ID. Accept it only for the original statement, so a
    // later SQL edit is still detected on databases that predate content checksums.
    override fun additionalLegacyChecksums(): Set<String> =
        if (checksum == ORIGINAL_CHECKSUM) setOf(id) else emptySet()

    private companion object {
        const val ORIGINAL_CHECKSUM = "68b4a4555b6e047b25b2ae3b5e40dfb71a3a3d13d299d23282e8c5734bb19a7e"
    }

    override fun up() {
        transaction(databaseFactory.database) {
            // Migrations run before tables are auto-created; a fresh database has nothing to backfill.
            if (!AuthAccountsTable.exists()) return@transaction
            exec(statement)
        }
    }
}
