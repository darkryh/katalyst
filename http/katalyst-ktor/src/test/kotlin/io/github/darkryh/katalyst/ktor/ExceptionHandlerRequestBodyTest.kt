package io.github.darkryh.katalyst.ktor

import io.github.darkryh.katalyst.ktor.builder.katalystExceptionHandler
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.serialization.Serializable

/**
 * Locks in the contract that request-body decode failures raised by `call.receive<T>()`
 * ([BadRequestException] subtypes) are routed by StatusPages to the most specific registered
 * handler, independent of declaration order and of which `katalystExceptionHandler` call
 * registered it, so an app-level catch-all `exception<Exception>` does not turn them into 500s.
 */
class ExceptionHandlerRequestBodyTest {

    @Serializable
    private data class SignupDto(val email: String, val password: String)

    private fun Application.badRequestHandlers(): Unit = katalystExceptionHandler {
        exception<BadRequestException> { call, _ ->
            call.respond(HttpStatusCode.BadRequest, "BAD_REQUEST")
        }
    }

    private fun Application.catchAllHandlers(): Unit = katalystExceptionHandler {
        exception<Exception> { call, _ ->
            call.respond(HttpStatusCode.InternalServerError, "INTERNAL")
        }
    }

    private fun Application.routes() {
        install(ContentNegotiation) { json() }
        routing {
            post("/signup") {
                call.receive<SignupDto>()
                call.respond(HttpStatusCode.Created, "ok")
            }
            post("/boom") { throw IllegalStateException("boom") }
        }
    }

    private suspend fun ApplicationTestBuilder.postJson(path: String, body: String) =
        client.post(path) {
            contentType(ContentType.Application.Json)
            setBody(body)
        }

    private suspend fun ApplicationTestBuilder.assertContract() {
        val malformed = postJson("/signup", "{not json")
        assertEquals(HttpStatusCode.BadRequest, malformed.status)
        assertEquals("BAD_REQUEST", malformed.bodyAsText())

        val missing = postJson("/signup", """{"email":"a@b.c"}""")
        assertEquals(HttpStatusCode.BadRequest, missing.status)
        assertEquals("BAD_REQUEST", missing.bodyAsText())

        val valid = postJson("/signup", """{"email":"a@b.c","password":"x"}""")
        assertEquals(HttpStatusCode.Created, valid.status)

        val boom = postJson("/boom", "{}")
        assertEquals(HttpStatusCode.InternalServerError, boom.status)
        assertEquals("INTERNAL", boom.bodyAsText())
    }

    @Test
    fun `specific BadRequestException handler declared first wins over catch-all`() = testApplication {
        application {
            katalystExceptionHandler {
                exception<BadRequestException> { call, _ ->
                    call.respond(HttpStatusCode.BadRequest, "BAD_REQUEST")
                }
                exception<Exception> { call, _ ->
                    call.respond(HttpStatusCode.InternalServerError, "INTERNAL")
                }
            }
            routes()
        }
        assertContract()
    }

    @Test
    fun `specific BadRequestException handler declared after catch-all still wins`() = testApplication {
        application {
            katalystExceptionHandler {
                exception<Exception> { call, _ ->
                    call.respond(HttpStatusCode.InternalServerError, "INTERNAL")
                }
                exception<BadRequestException> { call, _ ->
                    call.respond(HttpStatusCode.BadRequest, "BAD_REQUEST")
                }
            }
            routes()
        }
        assertContract()
    }

    @Test
    fun `handlers split across two functions - catch-all registered first`() = testApplication {
        application {
            catchAllHandlers()
            badRequestHandlers()
            routes()
        }
        assertContract()
    }

    @Test
    fun `handlers split across two functions - specific registered first`() = testApplication {
        application {
            badRequestHandlers()
            catchAllHandlers()
            routes()
        }
        assertContract()
    }
}
