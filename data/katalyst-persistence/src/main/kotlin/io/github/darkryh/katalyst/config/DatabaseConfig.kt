package io.github.darkryh.katalyst.config

import io.github.darkryh.katalyst.transactions.config.RetryPolicy
import io.github.darkryh.katalyst.database.sanitizeJdbcUrl

/**
 * Database configuration data class.
 *
 * Holds all configuration needed to establish a database connection
 * via HikariCP connection pool.
 *
 * @param url JDBC connection string (e.g., "jdbc:postgresql://localhost:5432/mydb")
 * @param driver JDBC driver class name (e.g., "org.postgresql.Driver")
 * @param username Database username
 * @param password Database password
 * @param maxPoolSize Maximum number of connections in the pool (default: 10)
 * @param minIdleConnections Minimum idle connections to maintain (default: 2)
 * @param connectionTimeout Connection timeout in milliseconds (default: 30000)
 * @param idleTimeout Idle timeout in milliseconds (default: 600000 = 10 minutes)
 * @param maxLifetime Maximum connection lifetime in milliseconds (default: 1800000 = 30 minutes)
 * @param autoCommit Whether connections auto-commit (default: false for transaction control)
 * @param transactionIsolation Transaction isolation level (default: TRANSACTION_REPEATABLE_READ)
 *
 * @param poolName Name used in Hikari pool diagnostics.
 * @param leakDetectionThreshold Milliseconds before reporting a potential leak, or zero to disable.
 * @param keepaliveTime Milliseconds between idle connection checks, or zero to disable.
 * @param validationTimeout Maximum milliseconds to validate a connection.
 * @param jdbcParallelism Maximum concurrent JDBC dispatcher tasks. Defaults to the larger of
 * 64 and twice [maxPoolSize].
 *
 * **Example:**
 * ```kotlin
 * val config = DatabaseConfig(
 *     url = "jdbc:postgresql://localhost:5432/katalyst_db",
 *     driver = "org.postgresql.Driver",
 *     username = "postgres",
 *     password = "secret",
 *     maxPoolSize = 20
 * )
 * ```
 */
data class DatabaseConfig(
    val url: String,
    val driver: String,
    val username: String,
    val password: String,
    val maxPoolSize: Int = 10,
    val minIdleConnections: Int = 2,
    val connectionTimeout: Long = 30000L,
    val idleTimeout: Long = 600000L,
    val maxLifetime: Long = 1800000L,
    val autoCommit: Boolean = false,
    val transactionIsolation: String = "TRANSACTION_REPEATABLE_READ",
    val poolName: String = "katalyst-pool",
    val leakDetectionThreshold: Long = 0,
    val keepaliveTime: Long = 0,
    val validationTimeout: Long = minOf(5_000L, connectionTimeout),
    val jdbcParallelism: Int? = null,
    /** Default for root transactions without an explicit transaction configuration. */
    val retryPolicy: RetryPolicy = RetryPolicy.automatic(),
) {
    /** Creates database settings with the default pool options. */
    constructor(
        url: String,
        driver: String,
        username: String,
        password: String,
        maxPoolSize: Int = 10,
        minIdleConnections: Int = 2,
        connectionTimeout: Long = 30_000,
        idleTimeout: Long = 600_000,
        maxLifetime: Long = 1_800_000,
        autoCommit: Boolean = false,
        transactionIsolation: String = "TRANSACTION_REPEATABLE_READ",
    ) : this(
        url, driver, username, password, maxPoolSize, minIdleConnections, connectionTimeout,
        idleTimeout, maxLifetime, autoCommit, transactionIsolation, poolName = "katalyst-pool",
        jdbcParallelism = null,
    )

    /** Copies the legacy settings while retaining the current pool options. */
    fun copy(
        url: String = this.url,
        driver: String = this.driver,
        username: String = this.username,
        password: String = this.password,
        maxPoolSize: Int = this.maxPoolSize,
        minIdleConnections: Int = this.minIdleConnections,
        connectionTimeout: Long = this.connectionTimeout,
        idleTimeout: Long = this.idleTimeout,
        maxLifetime: Long = this.maxLifetime,
        autoCommit: Boolean = this.autoCommit,
        transactionIsolation: String = this.transactionIsolation,
    ): DatabaseConfig = copy(
        url, driver, username, password, maxPoolSize, minIdleConnections, connectionTimeout,
        idleTimeout, maxLifetime, autoCommit, transactionIsolation, poolName = poolName,
        jdbcParallelism = jdbcParallelism,
    )

    /**
     * init the configuration.
     *
     * @throws IllegalArgumentException if configuration is invalid
     */
    init {
        require(url.isNotBlank()) { "Database URL cannot be blank" }
        require(driver.isNotBlank()) { "Database driver cannot be blank" }
        require(maxPoolSize > 0) { "Max pool size must be greater than 0" }
        require(jdbcParallelism == null || jdbcParallelism > 0) { "JDBC parallelism must be greater than 0" }
        require(minIdleConnections >= 0) { "Min idle connections cannot be negative" }
        require(minIdleConnections <= maxPoolSize) { "Min idle connections cannot exceed max pool size" }
        require(poolName.isNotBlank()) { "Pool name cannot be blank" }
        require(connectionTimeout >= 250) { "Connection timeout must be at least 250 ms" }
        require(validationTimeout >= 250) { "Validation timeout must be at least 250 ms" }
        require(idleTimeout >= 0) { "Idle timeout cannot be negative" }
        require(maxLifetime >= 0) { "Max lifetime cannot be negative" }
        require(keepaliveTime >= 0) { "Keepalive time cannot be negative" }
        require(leakDetectionThreshold >= 0) { "Leak detection threshold cannot be negative" }
    }

    /**
     * Credential-safe rendering.
     *
     * A `data class` generates a `toString()` that prints every property verbatim, so the default
     * put the database password into any log line, exception message or debugger frame that touched
     * this object — the single most likely place for a config object to surface. The URL is passed
     * through the same redactor used for boot logging, because it can carry userinfo credentials of
     * its own.
     *
     * `equals`/`hashCode` are deliberately left generated: two configs differing only by password
     * are genuinely different configs.
     */
    override fun toString(): String =
        "DatabaseConfig(" +
            "url=${sanitizeJdbcUrl(url)}, " +
            "driver=$driver, " +
            "username=$username, " +
            "password=***, " +
            "maxPoolSize=$maxPoolSize, " +
            "minIdleConnections=$minIdleConnections, " +
            "connectionTimeout=$connectionTimeout, " +
            "idleTimeout=$idleTimeout, " +
            "maxLifetime=$maxLifetime, " +
            "autoCommit=$autoCommit, " +
            "transactionIsolation=$transactionIsolation, " +
            "jdbcParallelism=$jdbcParallelism" +
            ")"
}