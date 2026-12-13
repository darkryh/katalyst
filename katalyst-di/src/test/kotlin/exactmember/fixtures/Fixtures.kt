package exactmember.fixtures

import io.github.darkryh.katalyst.core.component.Component
import io.github.darkryh.katalyst.ktor.builder.katalystRouting
import io.github.darkryh.katalyst.transactions.manager.DatabaseTransactionManager
import io.ktor.server.routing.Route

class ExactDep

@JvmInline
value class Tag(val value: String)

/** A private constructor has no direct call site; the exact member invoker reaches it. */
class PrivateConstructed private constructor(val dep: ExactDep) : Component

/** A value-class parameter beside a defaulted one that the container cannot supply. */
class ValueAndDefault(val tag: Tag, val dep: ExactDep, val label: String = "default-label") : Component

class WithProperty : Component {
    lateinit var transactionManager: DatabaseTransactionManager
}

/** Records the arguments the exact route invoker supplied. */
object RouteCalls {
    val seen = mutableListOf<List<Any?>>()
}

fun Route.parameterizedRoute(dep: ExactDep, label: String = "route-default", tag: Tag? = null) {
    RouteCalls.seen += listOf(dep, label, tag)
    katalystRouting { }
}

/** A private function without defaults has no direct call site. */
private fun Route.exactRoute(dep: ExactDep, tag: Tag) {
    RouteCalls.seen += listOf(dep, tag)
    katalystRouting { }
}
