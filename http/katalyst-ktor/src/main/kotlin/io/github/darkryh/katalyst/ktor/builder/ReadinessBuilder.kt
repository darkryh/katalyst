package io.github.darkryh.katalyst.ktor.builder

import io.github.darkryh.katalyst.core.lifecycle.ApplicationReadiness
import io.github.darkryh.katalyst.ktor.extension.getKatalystContainer
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * Installs a GET readiness probe at [path], relative to this route.
 *
 * Returns JSON with `ready`, `state`, and `failures`, using HTTP 200 when ready and 503 otherwise.
 * Install outside Ktor's `authenticate` blocks for unauthenticated probes.
 */
fun Route.katalystReadiness(path: String = "/readiness") {
    val readiness = getKatalystContainer().get(ApplicationReadiness::class)
    get(path) {
        val report = readiness.check()
        val body = buildJsonObject {
            put("ready", report.ready)
            put("state", report.state.name)
            putJsonArray("failures") {
                report.failures.forEach { failure ->
                    add(buildJsonObject {
                        put("check", failure.check)
                        put("reason", failure.reason)
                    })
                }
            }
        }
        call.response.headers.append(HttpHeaders.CacheControl, "no-store")
        call.respondText(
            body.toString(),
            ContentType.Application.Json,
            if (report.ready) HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable,
        )
    }
}
