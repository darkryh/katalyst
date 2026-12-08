package katalyst.ditest.routechar

import io.github.darkryh.katalyst.ktor.builder.katalystRouting
import io.ktor.server.routing.Route

/** Name ends in `Kt` but the member is an instance method, not static. */
class CharInstanceHolderKt {
    fun Route.charMemberRoute() = katalystRouting { }
}

/** Not a `*Kt` class and not static. */
object CharObjectHolder {
    fun Route.charObjectMemberRoute() = katalystRouting { }
}
