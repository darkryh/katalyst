package com.example.model

import io.github.darkryh.katalyst.core.component.Service
import io.github.darkryh.katalyst.core.persistence.Table
import io.github.darkryh.katalyst.core.persistence.mapping
import io.github.darkryh.katalyst.database.SqlExecutor
import io.github.darkryh.katalyst.repositories.CrudRepository
import io.github.darkryh.katalyst.repositories.Identifiable
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.javatime.timestamp
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import java.math.BigDecimal
import java.time.Instant

// Katalyst components in a library module. The application module only scans their package.

data class Account(
    override val id: Long? = null, val email: String, val balance: BigDecimal, val mood: Mood,
    val since: Instant, val active: Boolean = true, val note: String? = null,
) : Identifiable<Long>

object AccountsTable : LongIdTable("accounts"), Table<Long, Account> {
    val email = varchar("email", 80).uniqueIndex()
    val balance = decimal("balance", 10, 2)
    val mood = enumerationByName<Mood>("mood", 10)
    val since = timestamp("since")
    val active = bool("active").default(true)
    val note = text("note").nullable()

    override val mapping = mapping<Long, Account> {
        generatedId(id, Account::id)
        field(email, Account::email)
        field(balance, Account::balance)
        field(mood, Account::mood)
        field(since, Account::since)
        field(active, Account::active)
        field(note, Account::note)
        construct { Account(this[id], this[email], this[balance], this[mood], this[since], this[active], this[note]) }
    }
}

internal class AccountRepository : CrudRepository<Long, Account> {
    override val table: LongIdTable = AccountsTable
}

class AccountService internal constructor(private val accounts: AccountRepository, private val sql: SqlExecutor) : Service {
    /** The common path that must work with every JDBC driver. */
    suspend fun roundTrip(email: String): String {
        val account = Account(email = email, balance = "10.50".toBigDecimal(), mood = Mood.LOUD, since = Instant.parse("2026-01-02T03:04:05Z"))
        val saved = transactionManager.transaction { accounts.save(account) }
        val read = transactionManager.transaction { accounts.findById(saved.id!!) }
        check(read == account.copy(id = saved.id)) { "Read $read" }
        val rejected = runCatching { transactionManager.transaction { accounts.save(account) } }.exceptionOrNull()
        val count = sql.queryOne("SELECT COUNT(*) FROM accounts WHERE email = ?", listOf(email)) { it.getInt(1) }
        check(rejected != null && count == 1) { "The unique index accepted a duplicate, count $count" }
        return sql.queryOne("SELECT version()") { it.getString(1) }!!
    }

    suspend fun columns(): Map<String, String> = undone { columnRoundTrip() }
    suspend fun entities(): List<String> = undone { entityRoundTrip() }

    /** Types that the PostgreSQL driver builds itself, some of them by reflection. */
    suspend fun driverTypes(): Map<String, String> = listOf(
        "point(1, 2)", "interval '1 day 2 hours'", "int4range(1, 5)", "'(1,2),(3,4)'::box", "'12.5'::money",
        "'{\"a\":1}'::jsonb", "'192.168.0.1'::inet", "ARRAY[1.5, 2.5]::numeric[]", "now() > '2020-01-01'", "'<a/>'::xml",
        "'a b'::tsvector", "B'101'::bit(3)", "'{one,two}'::text[]", "current_date > '2020-01-01'", "12::oid",
    ).associateWith { expression ->
        sql.queryOne("SELECT $expression") { row ->
            when (val value = row.getObject(1)) {
                is java.sql.Array -> (value.array as Array<*>).contentToString()
                is java.sql.SQLXML -> value.string
                else -> "${value.javaClass.simpleName} $value"
            }
        }!!
    }

    /** The Java type of an array with one, two and three dimensions for each element type that the driver decodes. */
    suspend fun driverArrays(): Map<String, List<String>> = listOf(
        "oid", "int8", "int4", "int2", "float8", "float4", "bool", "text", "bytea", "numeric", "date", "time", "timestamptz", "uuid",
    ).associateWith { type ->
        (1..3).map { depth ->
            val expression = "ARRAY[".repeat(depth) + "NULL::$type" + "]".repeat(depth)
            sql.queryOne("SELECT $expression") { it.getArray(1).array.javaClass.simpleName }!!
        }
    }

    suspend fun connection(): String = sql.queryOne(
        "SELECT CONCAT(s.ssl, ' ', s.version, ' ', current_user) FROM pg_stat_ssl s WHERE s.pid = pg_backend_pid()",
    ) { it.getString(1) }!!

    /** Keeps the schema clean, so that the route can be called again. */
    private suspend fun <T> undone(block: () -> T): T = transactionManager.transaction {
        block().also { TransactionManager.current().rollback() }
    }
}
