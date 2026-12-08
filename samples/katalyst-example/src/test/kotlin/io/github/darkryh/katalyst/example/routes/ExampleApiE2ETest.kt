package io.github.darkryh.katalyst.example.routes

import io.github.darkryh.katalyst.example.api.dto.AuthResponse
import io.github.darkryh.katalyst.example.api.dto.ErrorResponse
import io.github.darkryh.katalyst.example.api.dto.LoginRequest
import io.github.darkryh.katalyst.example.api.dto.RegisterRequest
import io.github.darkryh.katalyst.example.api.dto.UserProfileResponse
import io.github.darkryh.katalyst.example.sampleJwtTestConfig
import io.github.darkryh.katalyst.example.service.UserProfileService
import io.github.darkryh.katalyst.testing.core.inMemoryDatabaseConfig
import io.github.darkryh.katalyst.testing.ktor.katalystTestApplication
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ExampleApiE2ETest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `register login and fetch profile over HTTP`() = katalystTestApplication(
        configureEnvironment = {
            database(inMemoryDatabaseConfig())
            config(sampleJwtTestConfig())
            scan("io.github.darkryh.katalyst.example")
        }
    ) { environment ->
        val email = "integration-${System.currentTimeMillis()}@example.com"
        val registerRequest = RegisterRequest(
            email = email,
            password = "Sup3rSecure!",
            displayName = "Integration User"
        )

        val registerResponse = client.post("/api/auth/register") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(registerRequest))
        }
        assertEquals(HttpStatusCode.Created, registerResponse.status)
        val registerBody = json.decodeFromString<AuthResponse>(registerResponse.bodyAsText())
        assertTrue(registerBody.token.isNotBlank())

        val loginResponse = client.post("/api/auth/login") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(LoginRequest(email = email, password = registerRequest.password)))
        }
        assertEquals(HttpStatusCode.OK, loginResponse.status)
        val loginBody = json.decodeFromString<AuthResponse>(loginResponse.bodyAsText())
        assertEquals(registerBody.email, loginBody.email)

        val profileResponse = client.get("/api/users/me") {
            header(HttpHeaders.Authorization, "Bearer ${registerBody.token}")
        }
        assertEquals(HttpStatusCode.OK, profileResponse.status)
        val profileBody = json.decodeFromString<UserProfileResponse>(profileResponse.bodyAsText())
        assertEquals(registerBody.accountId, profileBody.accountId)
        assertEquals(registerRequest.displayName, profileBody.displayName)

        val service = environment.get<UserProfileService>()
        assertTrue(service.listProfiles().any { it.accountId == registerBody.accountId })
    }

    private fun badBodyTest(path: String, body: String) = katalystTestApplication(
        configureEnvironment = {
            database(inMemoryDatabaseConfig())
            config(sampleJwtTestConfig())
            scan("io.github.darkryh.katalyst.example")
        }
    ) {
        val response = client.post(path) {
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        assertEquals(HttpStatusCode.BadRequest, response.status)
        val error = json.decodeFromString<ErrorResponse>(response.bodyAsText())
        assertEquals("BAD_REQUEST", error.error)
    }

    @Test
    fun `register with malformed JSON returns 400`() = badBodyTest("/api/auth/register", "{not json")

    @Test
    fun `register with missing fields returns 400`() =
        badBodyTest("/api/auth/register", """{"email":"a@b.c"}""")

    @Test
    fun `login with malformed JSON returns 400`() = badBodyTest("/api/auth/login", "{not json")

    @Test
    fun `login with missing fields returns 400`() =
        badBodyTest("/api/auth/login", """{"email":"a@b.c"}""")
}
