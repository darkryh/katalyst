package io.github.darkryh.katalyst.database

import java.sql.Connection
import java.sql.ResultSet

/**
 * Managed SQL execution API for bootstrap and custom JDBC scenarios.
 *
 * An executor uses its own database and joins the current Exposed transaction only when that
 * transaction belongs to the same Exposed database instance.
 */
interface SqlExecutor {

    /**
     * Executes [block] with a managed JDBC [Connection].
     *
     * When the current transaction belongs to this executor's database, the block shares its
     * connection and commit or rollback. Otherwise the block uses a connection from the executor's
     * own pool, including when the current transaction belongs to a different database.
     * For a pooled connection, the executor commits on success or rolls back on failure when
     * JDBC auto-commit is off, then returns the connection to the pool.
     */
    suspend fun <T> withConnection(block: (Connection) -> T): T

    /**
     * Executes a SQL update/DDL statement and returns affected row count.
     */
    suspend fun executeUpdate(sql: String, parameters: List<Any?> = emptyList()): Int

    /**
     * Executes multiple SQL statements within one managed connection context.
     *
     * Useful for startup preconditions/bootstrap DDL where several statements must run together.
     */
    suspend fun executeBatch(statements: List<String>)

    /**
     * Executes a SQL query and maps each row using [mapper].
     */
    suspend fun <T> query(
        sql: String,
        parameters: List<Any?> = emptyList(),
        mapper: (ResultSet) -> T
    ): List<T>

    /**
     * Executes a SQL query and returns the first mapped row, or null when no rows exist.
     */
    suspend fun <T> queryOne(
        sql: String,
        parameters: List<Any?> = emptyList(),
        mapper: (ResultSet) -> T
    ): T?
}
