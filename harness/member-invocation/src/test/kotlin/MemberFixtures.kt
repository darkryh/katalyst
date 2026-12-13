@file:Suppress("unused", "UNUSED_PARAMETER")

package member.fixtures

import io.github.darkryh.katalyst.core.component.Component
import io.github.darkryh.katalyst.core.persistence.SchemaTable
import io.github.darkryh.katalyst.ktor.builder.katalystRouting
import io.github.darkryh.katalyst.transactions.manager.DatabaseTransactionManager
import io.ktor.server.routing.Route
import member.foreign.ForeignBase
import org.jetbrains.exposed.v1.core.Table

/** One component, route, property or table per JVM access shape. Only names starting with `Hidden` are truly private. */
class MemberDep

@JvmInline
value class MemberTag(val value: String)

@JvmInline
value class MemberCount(val value: Int)

@JvmInline
private value class FileTag(val value: String)

interface Described {
    fun describe(): List<Any?>
}

private class FilePrivate(val dep: MemberDep, val label: String = "kept") : Component, Described {
    override fun describe() = listOf(dep, label)
}

/** The constructor is private, its default bridge is package-private. */
class PrivateWithDefault private constructor(val dep: MemberDep, val label: String = "kept") : Component, Described {
    override fun describe() = listOf(dep, label)
}

class HiddenConstructed private constructor(val dep: MemberDep) : Component, Described {
    override fun describe() = listOf<Any?>(dep)
}

class ValueArguments(
    val tag: MemberTag, val absent: MemberTag?, val count: MemberCount = MemberCount(3), val boxed: MemberCount? = null,
) : Component, Described {
    override fun describe() = listOf(tag, absent, count, boxed)
}

private class FileTagged(val tag: FileTag = FileTag("file"), val dep: MemberDep) : Component, Described {
    override fun describe() = listOf(tag.value, dep)
}

class ArrayArgument(val names: Array<String>, val sizes: IntArray = intArrayOf(1)) : Component, Described {
    override fun describe() = names.toList() + sizes.toList()
}

@JvmInline
value class ValueComponent(val dep: MemberDep) : Component, Described {
    override fun describe() = listOf<Any?>(dep)
}

@JvmInline
value class ValueComponentWithDefault(val label: String = "kept") : Component, Described {
    override fun describe() = listOf<Any?>(label)
}

@JvmInline
value class HiddenValueComponent private constructor(val dep: MemberDep) : Component, Described {
    override fun describe() = listOf<Any?>(dep)
}

interface Managed {
    fun manager(): DatabaseTransactionManager?
}

class InheritsProtected : ForeignBase()

private class FilePrivateProperty : Component, Managed {
    var transactions: DatabaseTransactionManager? = null
    override fun manager() = transactions
}

class HiddenProperty : Component, Managed {
    private var transactions: DatabaseTransactionManager? = null
    override fun manager() = transactions
}

class HiddenSetter : Component, Managed {
    lateinit var transactions: DatabaseTransactionManager private set
    override fun manager() = transactions
}

class FailingAccessors : Component, Managed {
    var assigned = 0
    var transactions: DatabaseTransactionManager?
        get() = error("getter failed")
        set(_) { assigned++; error("setter failed") }
    override fun manager() = null
}

private object FileObjectTable : Table("file_object"), SchemaTable

class CompanionTable {
    companion object : Table("companion"), SchemaTable
}

class HiddenCompanionTable {
    private companion object : Table("hidden_companion"), SchemaTable
}

object RouteCalls {
    val seen = mutableListOf<List<Any?>>()
}

private fun Route.privateWithDefault(dep: MemberDep, label: String = "kept") {
    RouteCalls.seen += listOf("privateWithDefault", dep, label)
    katalystRouting { }
}

private fun Route.hiddenRoute(dep: MemberDep) {
    RouteCalls.seen += listOf("hiddenRoute", dep)
    katalystRouting { }
}

private fun Route.taggedRoute(tag: MemberTag, absent: MemberTag?, count: MemberCount = MemberCount(3), file: FileTag? = null) {
    RouteCalls.seen += listOf("taggedRoute", tag, absent, count, file?.value)
    katalystRouting { }
}

internal fun plainFunctionRoute(route: Route, dep: MemberDep, label: String = "kept") {
    RouteCalls.seen += listOf("plainFunctionRoute", dep, label)
    route.katalystRouting { }
}
