package com.example.coverage

import com.auth0.jwk.JwkProviderBuilder
import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import io.github.darkryh.katalyst.config.provider.ConfigPrefix
import io.github.darkryh.katalyst.ktor.builder.katalystRouting
import io.github.darkryh.katalyst.ktor.extension.ktInject
import io.github.darkryh.katalyst.ktor.middleware.katalystMiddleware
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.jwt.JWTPrincipal
import io.ktor.server.auth.jwt.jwt
import io.ktor.server.auth.principal
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.serialization.Serializable
import java.net.URI
import java.util.concurrent.TimeUnit

@ConfigPrefix("jwt")
data class JwtConfig(val secret: String, val issuer: String, val jwks: String)

@Serializable
data class Claims(
    val subject: String?, val level: Int?, val big: Long?, val admin: Boolean?, val ratio: Double?,
    val roles: List<String>, val expires: Boolean, val nested: Map<String, String>,
)

@Suppress("unused")
fun Application.security() = katalystMiddleware {
    val config by ktInject<JwtConfig>()
    install(Authentication) {
        jwt("shared-secret") {
            verifier(JWT.require(Algorithm.HMAC256(config.secret)).withIssuer(config.issuer).build())
            validate { credential -> credential.subject?.let { JWTPrincipal(credential.payload) } }
        }
        jwt("remote-keys") {
            val keys = JwkProviderBuilder(URI(config.jwks).toURL()).cached(5, 1, TimeUnit.HOURS).rateLimited(10, 1, TimeUnit.MINUTES).build()
            verifier(keys, config.issuer)
            validate { JWTPrincipal(it.payload) }
        }
    }
}

@Suppress("unused")
fun Route.securedRoutes() = katalystRouting {
    for (scheme in listOf("shared-secret", "remote-keys")) {
        authenticate(scheme) {
            get("/claims/$scheme") {
                val token = checkNotNull(call.principal<JWTPrincipal>())
                call.respond(Claims(
                    token.subject, token.getClaim("level", Int::class), token.getClaim("big", Long::class),
                    token.getClaim("admin", Boolean::class), token.getClaim("ratio", Double::class),
                    token.getListClaim("roles", String::class), token.expiresAt != null,
                    token.payload.getClaim("nested").asMap().mapValues { it.value.toString() },
                ))
            }
        }
    }
}
