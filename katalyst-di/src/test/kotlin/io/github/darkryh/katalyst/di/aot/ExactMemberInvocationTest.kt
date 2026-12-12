package io.github.darkryh.katalyst.di.aot

import exactmember.fixtures.ExactDep
import exactmember.fixtures.PrivateConstructed
import exactmember.fixtures.RouteCalls
import exactmember.fixtures.Tag
import exactmember.fixtures.ValueAndDefault
import exactmember.fixtures.WithProperty
import io.github.darkryh.katalyst.aot.KatalystAotCompiler
import io.github.darkryh.katalyst.core.di.KatalystContainer
import io.github.darkryh.katalyst.di.internal.ComponentRegistrationOrchestrator
import io.github.darkryh.katalyst.di.invocation.CallableInvoker
import io.github.darkryh.katalyst.di.invocation.ParameterResolver
import io.github.darkryh.katalyst.di.test.TestBeanEngine
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import io.github.darkryh.katalyst.transactions.manager.DatabaseTransactionManager
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.jetbrains.exposed.v1.jdbc.Database
import org.junit.jupiter.api.io.TempDir
import java.io.DataInputStream
import java.io.File
import java.net.URLClassLoader
import kotlin.reflect.KClass
import kotlin.reflect.full.primaryConstructor
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Plan members that have no generated call site are invoked through the exact JVM member the linker recorded. Each
 * shape must produce what the legacy kotlin-reflect invocation produces.
 */
class ExactMemberInvocationTest {
    @TempDir
    lateinit var work: File

    private lateinit var engine: TestBeanEngine
    private val dependency = ExactDep()

    @BeforeTest
    fun setUp() {
        engine = TestBeanEngine().also { it.start(emptyList(), allowOverrides = true) }
        engine.registerInstance(dependency, ExactDep::class, emptyList(), null)
        engine.registerInstance(Tag("bound"), Tag::class, emptyList(), null)
        RouteCalls.seen.clear()
    }

    @AfterTest
    fun tearDown() {
        engine.stop()
    }

    private fun classes() = File(javaClass.protectionDomain.codeSource.location.toURI())

    /** The suite's own plan directory leads the test class path; it is linker output, never linker input. */
    private fun runtime(): List<File> = System.getProperty("java.class.path").split(File.pathSeparator)
        .map(::File).filter {
            it.exists() && it.canonicalFile != classes().canonicalFile && !it.resolve(PlanFormat.RESOURCE).exists()
        }

    private fun generate(name: String, root: String): File = work.resolve(name).also { output ->
        KatalystAotCompiler.generate(
            listOf(classes()), runtime(), Runtime.version().feature(), output, work.resolve("$name.json"),
            rootsOverride = listOf(root), mainClass = "example.Main",
        )
    }

    private fun load(output: File): LoadedPlan {
        val data = output.resolve(PlanFormat.RESOURCE).inputStream().buffered().use { PlanFormat.read(DataInputStream(it)) }
        return LoadedPlan(data, GeneratedFirstLoader(output, javaClass.classLoader))
    }

    /**
     * The suite's own plan directory is on the test class path and defines the same generated class names, so the
     * plan under test must win for its generated classes instead of resolving to the parent's.
     */
    private class GeneratedFirstLoader(
        output: File, parent: ClassLoader, private val missing: String? = null,
    ) : URLClassLoader(arrayOf(output.toURI().toURL()), parent) {
        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            if (name == missing) throw ClassNotFoundException(name)
            val generated = name.startsWith(PlanFormat.GENERATED_PACKAGE + ".") || PlanFormat.ACCESS_HELPER_PREFIX in name
            if (!generated) return super.loadClass(name, resolve)
            return synchronized(getClassLoadingLock(name)) {
                (findLoadedClass(name) ?: findClass(name)).also { if (resolve) resolveClass(it) }
            }
        }
    }

    private fun construct(plan: LoadedPlan, type: KClass<*>, container: KatalystContainer): Any {
        val component = plan.components.getValue(type.java.name)
        return if (component.factory == PlanFormat.NO_CALL_SITE) plan.invokeExactConstructor(component, container)
        else checkNotNull(plan.newInstance(component, container))
    }

    private fun legacy(type: KClass<*>, container: KatalystContainer = engine.container): Any =
        CallableInvoker.callConstructor(checkNotNull(type.primaryConstructor), ParameterResolver(container), type.qualifiedName!!)

    @Test
    fun `constructors without a generated call site match the reflective result`() {
        val plan = load(generate("components", "exactmember.fixtures"))
        val privateConstructed = plan.components.getValue(PrivateConstructed::class.java.name)
        assertEquals(PlanFormat.NO_CALL_SITE, privateConstructed.factory, "private constructors have no generated call site")

        assertSame(dependency, (construct(plan, PrivateConstructed::class, engine.container) as PrivateConstructed).dep)
        assertSame(dependency, (legacy(PrivateConstructed::class) as PrivateConstructed).dep)

        val actual = construct(plan, ValueAndDefault::class, engine.container) as ValueAndDefault
        val expected = legacy(ValueAndDefault::class) as ValueAndDefault
        assertEquals(expected.tag, actual.tag)
        assertEquals("default-label", actual.label)
        assertSame(expected.dep, actual.dep)
    }

    @Test
    fun `a required dependency that is missing fails like the reflective call`() {
        val plan = load(generate("missing", "exactmember.fixtures"))
        val empty = TestBeanEngine().also { it.start(emptyList(), allowOverrides = true) }
        try {
            val failure = assertFailsWith<Exception> { construct(plan, PrivateConstructed::class, empty.container) }
            val reflective = assertFailsWith<Exception> { legacy(PrivateConstructed::class, empty.container) }
            assertEquals(reflective.message, failure.message)
        } finally {
            empty.stop()
        }
    }

    @Test
    fun `routes with parameters are called directly with default masks`() {
        val plan = load(generate("routes", "exactmember.fixtures"))
        val installer = checkNotNull(plan.routeInstaller(plan.data.routes.single { it.name.startsWith("parameterizedRoute") }, engine.container))
        testApplication {
            application { routing { installer(this) } }
            startApplication()
        }
        assertEquals<List<List<Any?>>>(listOf(listOf(dependency, "route-default", Tag("bound"))), RouteCalls.seen)
    }

    @Test
    fun `a private route is invoked through its exact member`() {
        val plan = load(generate("private-route", "exactmember.fixtures"))
        val route = plan.data.routes.single { it.name.startsWith("exactRoute") }
        assertEquals(PlanFormat.NO_CALL_SITE, route.installer)
        val installer = LinkedMembers(plan).route(route, engine.container)
        testApplication {
            application { routing { installer(this) } }
            startApplication()
        }
        assertEquals<List<List<Any?>>>(listOf(listOf(dependency, Tag("bound"))), RouteCalls.seen)
    }

    @Test
    fun `well-known properties are assigned through their accessors and never overwritten`() {
        val plan = load(generate("properties", "exactmember.fixtures"))
        val manager = DatabaseTransactionManager(Database.connect("jdbc:h2:mem:exact-members;DB_CLOSE_DELAY=-1", driver = "org.h2.Driver"))
        engine.registerInstance(manager, DatabaseTransactionManager::class, emptyList(), null)
        val members = LinkedMembers(plan)

        val fresh = WithProperty()
        members.inject(fresh, engine.container)
        assertSame(manager, fresh.transactionManager)

        val preset = WithProperty().also {
            it.transactionManager = DatabaseTransactionManager(Database.connect("jdbc:h2:mem:exact-preset;DB_CLOSE_DELAY=-1", driver = "org.h2.Driver"))
        }
        val original = preset.transactionManager
        members.inject(preset, engine.container)
        assertSame(original, preset.transactionManager)
    }

    @Test
    fun `a route whose exact member was not linked fails registration with its cause`() {
        val plan = load(generate("unlinked", "exactmember.fixtures"))
        val broken = LoadedPlan(plan.data.copy(sections = plan.data.sections - "di-members"), plan.loader)
        val orchestrator = ComponentRegistrationOrchestrator(engine.container, engine)
        val failure = assertFailsWith<Throwable> { orchestrator.registerPlan(broken, setOf(DatabaseTransactionManager::class)) }
        assertTrue(generateSequence(failure) { it.cause }.any { it.message.orEmpty().contains("Missing exact route member") }, failure.toString())
    }

    @Test
    fun `a type missing from the launch is reported by name`() {
        val output = generate("missing-type", "exactmember.fixtures")
        val type = ExactDep::class.java.name
        val plan = LoadedPlan(load(output).data, GeneratedFirstLoader(output, javaClass.classLoader, missing = type))
        assertEquals(type, assertFailsWith<ClassNotFoundException> { plan.type(type) }.message)
        assertEquals(WithProperty::class, plan.type(WithProperty::class.java.name))
        assertTrue("Rebuild the Katalyst plan" in assertFailsWith<IllegalStateException> { plan.type("app.Unlinked") }.message.orEmpty())
    }

    @Test
    fun `an inner class component is a build error naming the class and the reason`() {
        val failure = assertFailsWith<Exception> { generate("unsupported", "exactmember.unsupported") }
        val message = generateSequence<Throwable>(failure) { it.cause }.mapNotNull { it.message }.joinToString(" | ")
        assertTrue("InnerComponent" in message && "inner class requires an outer receiver" in message, message)
    }
}
