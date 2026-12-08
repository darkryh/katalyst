@file:JvmName("CharRenamedFacade")

package katalyst.ditest.routechar

import io.github.darkryh.katalyst.ktor.builder.katalystRouting
import io.ktor.server.routing.Route

/** Qualifies in every way except that the file class is `CharRenamedFacade`, not `*Kt`. */
fun Route.charInRenamedFacade() = katalystRouting { }
