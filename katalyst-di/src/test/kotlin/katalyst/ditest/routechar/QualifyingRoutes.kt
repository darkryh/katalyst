package katalyst.ditest.routechar

import io.github.darkryh.katalyst.ktor.builder.katalystRouting
import io.github.darkryh.katalyst.ktor.middleware.katalystMiddleware
import io.ktor.server.application.Application
import io.ktor.server.routing.Route

/*
 * Route-discovery fixtures. Every function in THIS file qualifies; the sibling files each break
 * exactly one rule. They live under `katalyst.ditest` so no other test's scan sees them.
 */

fun Route.charRouteOne() = katalystRouting { }

fun Application.charAppTwo() = katalystMiddleware { }

fun Route.charRouteThree() {
    katalystRouting { }
}

// Visibility is not part of the discovery rules: private/internal top-level functions are still
// public-or-private *static* methods of the file class, so they are found today.
private fun Route.charPrivateRoute() = katalystRouting { }

internal fun Route.charInternalRoute() = katalystRouting { }
