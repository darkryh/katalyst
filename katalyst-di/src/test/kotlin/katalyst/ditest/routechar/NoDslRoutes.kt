package katalyst.ditest.routechar

import io.ktor.server.routing.Route

/** Right shape, but never calls the Katalyst DSL: found by reflection, dropped by the bytecode check. */
fun Route.charNoDsl() {
    // Intentionally empty.
}
