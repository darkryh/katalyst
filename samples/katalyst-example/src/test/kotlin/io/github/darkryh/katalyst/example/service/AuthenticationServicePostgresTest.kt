package io.github.darkryh.katalyst.example.service

import io.github.darkryh.katalyst.config.DatabaseConfig
import io.github.darkryh.katalyst.example.api.dto.LoginRequest
import io.github.darkryh.katalyst.example.api.dto.RegisterRequest
import io.github.darkryh.katalyst.example.sampleJwtTestConfig
import io.github.darkryh.katalyst.testing.core.KatalystTestEnvironment
import io.github.darkryh.katalyst.testing.core.katalystTestEnvironment
import io.github.darkryh.katalyst.testing.database.TestDatabase
import io.github.darkryh.katalyst.testing.database.TestDialect
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class AuthenticationServicePostgresTest {

    private lateinit var postgres: TestDatabase
    private lateinit var environment: KatalystTestEnvironment

    @BeforeTest
    fun setUp() {
        postgres = TestDatabase.open(TestDialect.POSTGRES)
        val config = DatabaseConfig(
            url = postgres.url,
            driver = postgres.dialect.driver,
            username = postgres.user,
            password = postgres.password
        )

        environment = katalystTestEnvironment {
            database(config)
            config(sampleJwtTestConfig())
            scan("io.github.darkryh.katalyst.example")
        }
    }

    @AfterTest
    fun tearDown() {
        if (!::postgres.isInitialized) return
        postgres.use { if (::environment.isInitialized) environment.close() }
    }

    @Test
    fun `register flow works against postgres`() = runBlocking {
        val service = environment.get<AuthenticationService>()
        val email = "pg-${System.currentTimeMillis()}@example.com"
        val registerResponse = service.register(
            RegisterRequest(
                email = email,
                password = "Sup3rSecure!",
                displayName = "Postgres User"
            )
        )
        assertTrue(registerResponse.token.isNotBlank())

        val loginResponse = service.login(LoginRequest(email = email, password = "Sup3rSecure!"))
        assertEquals(registerResponse.email, loginResponse.email)
    }
}
