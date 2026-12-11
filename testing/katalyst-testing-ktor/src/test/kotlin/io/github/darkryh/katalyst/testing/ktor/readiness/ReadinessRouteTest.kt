package io.github.darkryh.katalyst.testing.ktor.readiness

import io.github.darkryh.katalyst.core.config.ConfigException
import io.github.darkryh.katalyst.core.di.get
import io.github.darkryh.katalyst.core.lifecycle.ApplicationReadiness
import io.github.darkryh.katalyst.core.lifecycle.ReadinessState
import io.github.darkryh.katalyst.ktor.builder.katalystReadiness
import io.github.darkryh.katalyst.testing.ktor.katalystTestApplication
import io.github.darkryh.katalyst.testing.ktor.readiness.fixtures.CheckSignals
import io.github.darkryh.katalyst.testing.ktor.readiness.fixtures.FirstCheck
import io.github.darkryh.katalyst.testing.ktor.readiness.fixtures.SecondCheck
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.basic
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class ReadinessRouteTest {
    @Test
    fun `discovered checks run concurrently and every failure is rendered without content negotiation`() =
        katalystTestApplication(configureEnvironment = {
            scan("io.github.darkryh.katalyst.testing.ktor.readiness.fixtures")
            config("readiness.check-timeout-ms", 5_000L)
            disableScheduler()
        }) { environment ->
            val signals = environment.container.get<CheckSignals>()
            val response = client.get("/probe")
            assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
            val body = response.readinessBody()
            assertFalse(body.getValue("ready").jsonPrimitive.boolean)
            assertEquals("READY", body.getValue("state").jsonPrimitive.content)
            assertEquals(
                mapOf(
                    FirstCheck::class.java.name to "Replica says \"wait\"\nRetry shortly",
                    SecondCheck::class.java.name to "Check threw IllegalStateException",
                ),
                body.failureReasons(),
            )

            signals.passing = true
            val ready = client.get("/probe")
            assertEquals(HttpStatusCode.OK, ready.status)
            assertEquals(Json.parseToJsonElement("""{"ready":true,"state":"READY","failures":[]}"""), ready.readinessBody())
            assertEquals(HttpStatusCode.NotFound, client.get("/readiness").status)
        }

    @Test
    fun `configured timeout and thrown exception are both reported as 503`() =
        katalystTestApplication(configureEnvironment = {
            scan("io.github.darkryh.katalyst.testing.ktor.readiness.fixtures")
            config("readiness.check-timeout-ms", 50L)
            disableScheduler()
        }) { environment ->
            environment.container.get<CheckSignals>().testTimeout = true
            val response = client.get("/probe")
            assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
            assertEquals(
                mapOf(
                    FirstCheck::class.java.name to "Timed out after 50 ms",
                    SecondCheck::class.java.name to "Check threw IllegalStateException",
                ),
                response.readinessBody().failureReasons(),
            )
        }

    @Test
    fun `without checks readiness follows the lifecycle and probe is public alongside authentication`() {
        lateinit var readiness: ApplicationReadiness
        katalystTestApplication(
            configureEnvironment = { disableScheduler() },
            applicationConfig = {
                install(Authentication) {
                    basic("protected") { validate { null } }
                }
                routing {
                    katalystReadiness()
                    authenticate("protected") {
                        get("/private") { call.respondText("protected") }
                    }
                }
            },
        ) { environment ->
            readiness = environment.container.get()
            val response = client.get("/readiness")
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(Json.parseToJsonElement("""{"ready":true,"state":"READY","failures":[]}"""), response.readinessBody())
            assertEquals(HttpStatusCode.Unauthorized, client.get("/private").status)
        }
        assertEquals(ReadinessState.STOPPING, readiness.state)
    }

    @Test
    fun `before runtime ready hooks a check-free application returns starting`() =
        katalystTestApplication(
            configureEnvironment = {
                runRuntimeReadyInitializers(false)
                disableScheduler()
            },
            applicationConfig = { routing { katalystReadiness() } },
        ) {
            val response = client.get("/readiness")
            assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
            assertEquals(Json.parseToJsonElement("""{"ready":false,"state":"STARTING","failures":[]}"""), response.readinessBody())
        }

    @Test
    fun `invalid readiness timeout names the configuration key at boot`() {
        val failure = assertFailsWith<ConfigException> {
            katalystTestApplication(configureEnvironment = {
                disableScheduler()
                config("readiness.check-timeout-ms", 0L)
            }) { error("bootstrap should have failed") }
        }
        assertContains(failure.message.orEmpty(), "readiness.check-timeout-ms must be positive")
    }

    private suspend fun HttpResponse.readinessBody(): kotlinx.serialization.json.JsonObject {
        assertEquals(ContentType.Application.Json, contentType()?.withoutParameters())
        assertEquals("no-store", headers[HttpHeaders.CacheControl])
        return Json.parseToJsonElement(bodyAsText()).jsonObject
    }

    private fun kotlinx.serialization.json.JsonObject.failureReasons(): Map<String, String> =
        getValue("failures").jsonArray.associate {
            val failure = it.jsonObject
            failure.getValue("check").jsonPrimitive.content to failure.getValue("reason").jsonPrimitive.content
        }
}
