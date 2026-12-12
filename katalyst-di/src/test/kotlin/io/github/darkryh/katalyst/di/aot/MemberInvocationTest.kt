package io.github.darkryh.katalyst.di.aot

import io.github.darkryh.katalyst.core.di.KatalystContainer
import io.github.darkryh.katalyst.core.exception.BeanNotFoundException
import io.github.darkryh.katalyst.di.internal.AutoBindingRegistrar
import io.github.darkryh.katalyst.di.internal.TableRegistry
import io.github.darkryh.katalyst.di.invocation.CallableInvoker
import io.github.darkryh.katalyst.di.invocation.ParameterResolver
import io.github.darkryh.katalyst.di.test.TestBeanEngine
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import io.github.darkryh.katalyst.transactions.manager.DatabaseTransactionManager
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import member.fixtures.Described
import member.fixtures.FailingAccessors
import member.fixtures.Managed
import member.fixtures.MemberCount
import member.fixtures.MemberDep
import member.fixtures.MemberTag
import member.fixtures.RouteCalls
import member.fixtures.ValueComponentWithDefault
import org.jetbrains.exposed.v1.jdbc.Database
import kotlin.reflect.KClass
import kotlin.reflect.full.primaryConstructor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

/**
 * Runs each member shape of the `member` fixtures through the suite's own plan, whose generated helpers share the
 * fixtures' class loader as in an application. `MemberLinkingTest` pins which shapes are direct.
 */
class MemberInvocationTest {
    private val plan = LoadedPlan.load(listOf("member.fixtures", "member.foreign"))
    private val dep = MemberDep()
    private val bound = mapOf<KClass<*>, Any>(
        MemberDep::class to dep, MemberTag::class to MemberTag("bound"), MemberCount::class to MemberCount(9),
        String::class to "bound", Array<String>::class to arrayOf("a", "b"), IntArray::class to intArrayOf(7),
    )

    private class Recording(private val bound: Map<KClass<*>, Any>) : KatalystContainer {
        val calls = mutableListOf<Pair<KClass<*>, String?>>()

        @Suppress("UNCHECKED_CAST")
        override fun <T : Any> get(type: KClass<T>, qualifier: String?): T {
            calls += type to qualifier
            return (bound[type] ?: throw BeanNotFoundException(type, qualifier)) as T
        }

        override fun <T : Any> getOrNull(type: KClass<T>, qualifier: String?): T? = null
        override fun <T : Any> getAll(type: KClass<T>): List<T> = emptyList()
        override fun contains(type: KClass<*>, qualifier: String?): Boolean = false
    }

    /** What the caller sees: the resolved members or the whole failure, and the container requests that led there. */
    private fun observe(bound: Map<KClass<*>, Any>, build: (KatalystContainer) -> Any): Pair<Any, List<Pair<KClass<*>, String?>>> {
        val container = Recording(bound)
        val result = runCatching { (build(container) as Described).describe() }.getOrElse { failure ->
            generateSequence(failure) { it.cause }.map { "${it.javaClass.name}: ${it.message}" }.toList()
        }
        return result to container.calls
    }

    @Test
    fun `every constructor shape behaves like the reflective Kotlin call`() {
        val described = plan.components.values.filter { Described::class.java.isAssignableFrom(Class.forName(it.name)) }
        assertEquals(9, described.size)
        for (component in described) {
            for (values in listOf(bound, bound - listOf(String::class, MemberCount::class, IntArray::class), emptyMap())) {
                val expected = observe(values) {
                    val type = Class.forName(component.name).kotlin
                    // kotlin-reflect cannot use the default of a value class constructor.
                    if (type == ValueComponentWithDefault::class) ValueComponentWithDefault(defaulted(it)) else
                        CallableInvoker.callConstructor(checkNotNull(type.primaryConstructor), ParameterResolver(it), type.qualifiedName!!)
                }
                val actual = observe(values) { container ->
                    if (component.factory == PlanFormat.NO_CALL_SITE) plan.invokeExactConstructor(component, container)
                    else checkNotNull(plan.newInstance(component, container))
                }
                assertEquals(expected, actual, component.name)
            }
        }
    }

    private fun defaulted(container: KatalystContainer): String =
        try { container.get(String::class) } catch (_: BeanNotFoundException) { "kept" }

    @Test
    fun `every property shape is injected once`() {
        fun manager(name: String) = DatabaseTransactionManager(
            Database.connect("jdbc:h2:mem:member-$name;DB_CLOSE_DELAY=-1", driver = "org.h2.Driver"))
        val first = Recording(mapOf(DatabaseTransactionManager::class to manager("first")))
        val second = Recording(mapOf(DatabaseTransactionManager::class to manager("second")))
        val members = LinkedMembers(plan)
        val owners = plan.components.values.filter { Managed::class.java.isAssignableFrom(Class.forName(it.name)) }
        assertEquals(5, owners.size)
        for (component in owners) {
            val instance = checkNotNull(plan.newInstance(component, first)) as Managed
            members.inject(instance, first)
            if (instance is FailingAccessors) {
                // Both accessors throw. The failure is logged and boot continues.
                assertEquals(1, instance.assigned)
                continue
            }
            val injected = instance.manager()
            assertSame<Any?>(first.get(DatabaseTransactionManager::class, null), injected, component.name)
            members.inject(instance, second)
            assertSame(injected, instance.manager(), component.name)
        }
    }

    @Test
    fun `every table shape yields its instance`() {
        val engine = TestBeanEngine().also { it.start(emptyList(), allowOverrides = true) }
        TableRegistry.reset()
        try {
            AutoBindingRegistrar(engine.container, engine).registerPlannedTables(plan)
            assertEquals(setOf("file_object", "companion", "hidden_companion", "file_class", "hidden_constructor"),
                TableRegistry.getAll().map { it.tableName }.toSet())
        } finally {
            TableRegistry.reset()
            engine.stop()
        }
    }

    @Test
    fun `every route shape receives its arguments and keeps its defaults`() {
        fun install(values: Map<KClass<*>, Any>): Map<Any?, List<Any?>> {
            RouteCalls.seen.clear()
            val container = Recording(values)
            val members = LinkedMembers(plan)
            testApplication {
                application {
                    routing {
                        for (route in plan.data.routes) (plan.routeInstaller(route, container) ?: members.route(route, container))(this)
                    }
                }
                startApplication()
            }
            return RouteCalls.seen.associate { it.first() to it.drop(1) }
        }
        assertEquals(mapOf<Any?, List<Any?>>(
            "privateWithDefault" to listOf(dep, "bound"), "hiddenRoute" to listOf(dep),
            "taggedRoute" to listOf(MemberTag("bound"), MemberTag("bound"), MemberCount(9), null),
            "plainFunctionRoute" to listOf(dep, "bound"),
        ), install(bound))
        assertEquals(mapOf<Any?, List<Any?>>(
            "privateWithDefault" to listOf(dep, "kept"), "hiddenRoute" to listOf(dep),
            "taggedRoute" to listOf(MemberTag("bound"), MemberTag("bound"), MemberCount(3), null),
            "plainFunctionRoute" to listOf(dep, "kept"),
        ), install(bound - listOf(String::class, MemberCount::class)))

        for (route in plan.data.routes) {
            val empty = Recording(emptyMap())
            val install = plan.routeInstaller(route, empty) ?: LinkedMembers(plan).route(route, empty)
            testApplication {
                application {
                    routing {
                        val failure = assertFailsWith<Exception> { install(this) }
                        assertEquals(true, "route function ${route.owner}.${route.name}" in failure.message.orEmpty(), failure.toString())
                    }
                }
                startApplication()
            }
        }
    }
}
