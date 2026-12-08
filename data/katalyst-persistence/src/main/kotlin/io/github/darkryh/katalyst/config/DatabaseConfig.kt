package io.github.darkryh.katalyst.config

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
) {
    @Deprecated("Retained for binary compatibility", level = DeprecationLevel.HIDDEN)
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
    )

    @Deprecated("Retained for binary compatibility", level = DeprecationLevel.HIDDEN)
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
        require(minIdleConnections >= 0) { "Min idle connections cannot be negative" }
        require(minIdleConnections <= maxPoolSize) { "Min idle connections cannot exceed max pool size" }
        require(poolName.isNotBlank()) { "Pool name cannot be blank" }
        require(connectionTimeout >= 250) { "Connection timeout must be at least 250 ms" }
        require(validationTimeout in 250..connectionTimeout) {
            "Validation timeout must be at least 250 ms and no greater than connection timeout"
        }
        require(idleTimeout == 0L || idleTimeout >= 10_000) { "Idle timeout must be 0 or at least 10000 ms" }
        require(maxLifetime == 0L || maxLifetime >= 30_000) { "Max lifetime must be 0 or at least 30000 ms" }
        require(idleTimeout == 0L || maxLifetime == 0L || minIdleConnections == maxPoolSize ||
            idleTimeout <= maxLifetime - 1_000
        ) {
            "Idle timeout must be at least 1000 ms below a finite max lifetime in a variable-size pool"
        }
        require(keepaliveTime == 0L || keepaliveTime >= 30_000 && (maxLifetime == 0L || keepaliveTime < maxLifetime)) {
            "Keepalive time must be 0 or at least 30000 ms and less than a finite max lifetime"
        }
        require(leakDetectionThreshold == 0L ||
            leakDetectionThreshold >= 2_000 && (maxLifetime == 0L || leakDetectionThreshold <= maxLifetime)
        ) {
            "Leak detection threshold must be 0 or at least 2000 ms and no greater than a finite max lifetime"
        }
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
            "transactionIsolation=$transactionIsolation" +
            ")"
}