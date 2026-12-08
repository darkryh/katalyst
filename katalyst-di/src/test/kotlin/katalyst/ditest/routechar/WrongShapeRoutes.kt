package katalyst.ditest.routechar

import io.github.darkryh.katalyst.ktor.builder.katalystRouting
import io.ktor.server.application.Application
import io.ktor.server.routing.Route

/** Calls the DSL but returns a value instead of Unit: rejected by the return-type rule. */
fun Route.charReturnsValue(): Int {
    katalystRouting { }
    return 1
}

/** Calls the DSL but the first parameter is neither Route nor Application. */
fun charWrongFirstParameter(name: String, application: Application) {
    application.katalystRouting { }
    name.length
}

/** Calls the DSL but is a *second*-parameter Route: only the FIRST parameter counts. */
fun charRouteAsSecondParameter(name: String, route: Route) {
    route.katalystRouting { }
    name.length
}

/** No parameters at all. */
fun charNoParameters() {
    // Intentionally empty.
}
