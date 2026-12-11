package io.github.darkryh.katalyst.testing.database

import org.junit.jupiter.api.Assumptions
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.JdbcDatabaseContainer
import org.testcontainers.mariadb.MariaDBContainer
import org.testcontainers.mysql.MySQLContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID

/** Database engines used by the repository's integration tests. */
enum class TestDialect(val driver: String) {
    POSTGRES("org.postgresql.Driver"),
    MYSQL("com.mysql.cj.jdbc.Driver"),
    MARIADB("org.mariadb.jdbc.Driver"),
}

/** A disposable schema or catalog on an externally supplied database or a local container. */
class TestDatabase private constructor(
    val dialect: TestDialect,
    val url: String,
    val user: String,
    val password: String,
    val namespace: String,
    private val baseUrl: String,
    private val namespaceKind: String,
    private val container: JdbcDatabaseContainer<*>?,
) : AutoCloseable {
    /** Connects to the isolated test namespace. */
    fun connect(): Connection = DriverManager.getConnection(url, user, password)

    /** Connects to the original database for namespace management and fault injection. */
    fun connectToBase(): Connection = DriverManager.getConnection(baseUrl, user, password)

    override fun close() {
        try {
            connectToBase().use { connection ->
                connection.createStatement().use {
                    val cascade = if (namespaceKind == "SCHEMA") " CASCADE" else ""
                    it.execute("DROP $namespaceKind IF EXISTS $namespace$cascade")
                }
            }
        } finally {
            container?.close()
        }
    }

    companion object {
        /** Uses configured credentials first and Docker as a fallback. The caller owns the namespace. */
        fun open(dialect: TestDialect, isolateCatalog: Boolean = false): TestDatabase {
            val prefix = "KATALYST_TEST_${dialect.name}"
            val configuredUrl = System.getenv("${prefix}_URL")?.takeIf(String::isNotBlank)
            val container = if (configuredUrl == null) startContainer(dialect, prefix) else null
            try {
                val baseUrl = configuredUrl ?: checkNotNull(container).jdbcUrl
                val user = container?.username ?: System.getenv("${prefix}_USER").orEmpty()
                val password = container?.password ?: System.getenv("${prefix}_PASSWORD").orEmpty()
                val namespace = "katalyst_test_${UUID.randomUUID().toString().replace("-", "")}"
                val useSchema = dialect == TestDialect.POSTGRES && !isolateCatalog
                val kind = if (useSchema) "SCHEMA" else "DATABASE"
                val url = if (useSchema) {
                    val separator = if ('?' in baseUrl) '&' else '?'
                    "$baseUrl${separator}currentSchema=$namespace"
                } else {
                    val address = baseUrl.substringBefore('?')
                    require(address.contains("://") && '/' in address.substringAfter("://")) {
                        "${prefix}_URL must include an explicit database path, such as /verify"
                    }
                    address.substringBeforeLast('/') + "/$namespace" + baseUrl.removePrefix(address)
                }

                Class.forName(dialect.driver)
                DriverManager.getConnection(baseUrl, user, password).use { connection ->
                    connection.createStatement().use { it.execute("CREATE $kind $namespace") }
                }
                return TestDatabase(dialect, url, user, password, namespace, baseUrl, kind, container)
            } catch (failure: Throwable) {
                try {
                    container?.close()
                } catch (cleanup: Exception) {
                    failure.addSuppressed(cleanup)
                }
                throw failure
            }
        }

        private fun startContainer(dialect: TestDialect, prefix: String): JdbcDatabaseContainer<*> {
            val dockerAvailable = runCatching { DockerClientFactory.instance().isDockerAvailable }.getOrDefault(false)
            if (!dockerAvailable) {
                val reason = "${dialect.name} is unavailable. Set ${prefix}_URL/USER/PASSWORD or make Docker available."
                if (System.getenv("KATALYST_TEST_REQUIRE_DATABASES").equals("true", ignoreCase = true)) {
                    error(reason)
                }
                Assumptions.abort<Unit>(reason)
            }
            val container = when (dialect) {
                TestDialect.POSTGRES -> PostgreSQLContainer("postgres:16")
                TestDialect.MYSQL -> MySQLContainer("mysql:8.4")
                    .withUsername("root")
                    .withUrlParam("allowPublicKeyRetrieval", "true")
                TestDialect.MARIADB -> MariaDBContainer("mariadb:11").withUsername("root")
            }
            try {
                container.start()
                return container
            } catch (failure: Exception) {
                try {
                    container.close()
                } catch (cleanup: Exception) {
                    failure.addSuppressed(cleanup)
                }
                throw failure
            }
        }
    }
}
