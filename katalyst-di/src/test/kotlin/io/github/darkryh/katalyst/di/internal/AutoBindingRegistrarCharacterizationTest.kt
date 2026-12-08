package io.github.darkryh.katalyst.di.internal

import io.github.darkryh.katalyst.core.component.Component
import io.github.darkryh.katalyst.di.registry.RegistryManager
import io.github.darkryh.katalyst.di.test.TestBeanEngine
import io.github.darkryh.katalyst.transactions.manager.DatabaseTransactionManager
import org.jetbrains.exposed.v1.jdbc.Database
import java.lang.reflect.Method
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

/**
 * Pins what [AutoBindingRegistrar] discovers and injects TODAY (route functions, tables, property
 * injection targets), so reflection/classpath-scan refactors cannot silently change semantics.
 *
 * Fixtures live under `katalyst.ditest.routechar` / `katalyst.ditest.chartables`, outside
 * `io.github.darkryh.katalyst`, so no other test scans them.
 */
class AutoBindingRegistrarCharacterizationTest {

    private lateinit var engine: TestBeanEngine

    @BeforeTest
    fun setUp() {
        engine = TestBeanEngine()
        engine.start(emptyList(), allowOverrides = true)
    }

    @AfterTest
    fun tearDown() {
        RegistryManager.resetAll()
        engine.stop()
    }

    private fun registrar(vararg packages: String) =
        AutoBindingRegistrar(container = engine.container, beanEngine = engine, scanPackages = arrayOf(*packages))

    private fun Method.label() = "${declaringClass.simpleName}#$name"

    // ---------------------------------------------------------------- route discovery

    private fun reflectiveRouteCandidates(registrar: AutoBindingRegistrar): List<Method> {
        val discover = AutoBindingRegistrar::class.java.getDeclaredMethod("discoverRouteFunctions")
            .apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        return discover.invoke(registrar) as List<Method>
    }

    @Test
    fun `reflective stage keeps only static Kt-facade Unit functions whose first parameter is Route or Application`() {
        val candidates = reflectiveRouteCandidates(registrar(ROUTE_PACKAGE))
        // Quirk pinned on purpose: Kotlin compiles `= katalystRouting { ... }` lambdas into static
        // `name$lambda$0(Route)` methods (not flagged ACC_SYNTHETIC), which pass the same shape rules. They never call
        // the DSL themselves, so the bytecode stage (next test) discards them.
        val lambdaBodies = candidates.filter { "\$lambda\$" in it.name }
        assertEquals(true, lambdaBodies.isNotEmpty(), "lambda bodies are expected among the reflective candidates")
        val labels = candidates.filterNot { it in lambdaBodies }.map { it.label() }.toSet()

        assertEquals(
            setOf(
                // QualifyingRoutes.kt: all of its functions, regardless of visibility or receiver kind
                "QualifyingRoutesKt#charRouteOne",
                "QualifyingRoutesKt#charAppTwo",
                "QualifyingRoutesKt#charRouteThree",
                "QualifyingRoutesKt#charPrivateRoute",
                "QualifyingRoutesKt#charInternalRoute",
                // right shape, no DSL call: only the bytecode stage drops it
                "NoDslRoutesKt#charNoDsl",
            ),
            labels,
        )
    }

    @Test
    fun `negative shape rules each exclude their function`() {
        val labels = reflectiveRouteCandidates(registrar(ROUTE_PACKAGE)).map { it.name }.toSet()

        assertNull(labels.firstOrNull { it == "charReturnsValue" }, "non-Unit return type must be rejected")
        assertNull(labels.firstOrNull { it == "charWrongFirstParameter" }, "first parameter must be Route/Application")
        assertNull(labels.firstOrNull { it == "charRouteAsSecondParameter" }, "only the FIRST parameter counts")
        assertNull(labels.firstOrNull { it == "charNoParameters" }, "a function needs a receiver/first parameter")
        assertNull(labels.firstOrNull { it == "charInRenamedFacade" }, "the file class name must end in Kt")
        assertNull(labels.firstOrNull { it == "charMemberRoute" }, "instance methods are not static")
        assertNull(labels.firstOrNull { it == "charObjectMemberRoute" }, "object members are not top-level statics")
    }

    @Test
    fun `registration keeps every qualifying function and drops those that never call the DSL`() {
        registrar(ROUTE_PACKAGE).registerRouteFunctions()

        val registered = KtorModuleRegistry.consume().map { module ->
            val method = module.javaClass.getDeclaredField("method").apply { isAccessible = true }.get(module) as Method
            method.label()
        }

        assertEquals(
            listOf(
                "QualifyingRoutesKt#charAppTwo",
                "QualifyingRoutesKt#charInternalRoute",
                "QualifyingRoutesKt#charPrivateRoute",
                "QualifyingRoutesKt#charRouteOne",
                "QualifyingRoutesKt#charRouteThree",
            ),
            registered.sorted(),
            "multiple qualifying functions in one file must all be found; NoDslRoutesKt#charNoDsl must be ignored",
        )
    }

    @Test
    fun `route discovery with no scan packages finds nothing`() {
        registrar().registerRouteFunctions()
        assertEquals(emptyList(), KtorModuleRegistry.consume())
    }

    // ---------------------------------------------------------------- table discovery

    @Test
    fun `table discovery registers concrete marked tables only`() {
        registrar(TABLE_PACKAGE).registerTables()

        val registered = TableRegistry.getAll().map { it::class.java.simpleName }.toSet()
        assertEquals(
            setOf("CharObjectTable", "CharClassTable", "CharChildOfAbstractTable"),
            registered,
            "abstract bases and Exposed tables lacking the Katalyst marker must not be registered",
        )
    }

    @Test
    fun `table discovery reuses the object INSTANCE and constructs plain classes`() {
        registrar(TABLE_PACKAGE).registerTables()

        val objectTable = TableRegistry.getAll().single { it::class.java.simpleName == "CharObjectTable" }
        assertSame(katalyst.ditest.chartables.CharObjectTable, objectTable)
    }

    @Test
    fun `table discovery with no scan packages is skipped`() {
        registrar().registerTables()
        assertEquals(emptyList(), TableRegistry.getAll())
    }

    // ---------------------------------------------------------------- property injection

    @Test
    fun `property injection targets only mutable properties typed as a well-known service`() {
        val transactionManager = DatabaseTransactionManager(
            Database.connect(
                url = "jdbc:h2:mem:char-injection;DB_CLOSE_DELAY=-1",
                driver = "org.h2.Driver",
            )
        )
        engine.registerInstance(transactionManager, DatabaseTransactionManager::class)
        val alreadySet = DatabaseTransactionManager(
            Database.connect(url = "jdbc:h2:mem:char-injection-2;DB_CLOSE_DELAY=-1", driver = "org.h2.Driver")
        )

        val component = InjectionTargets().also { it.preset = alreadySet }
        registrar().injectWellKnownProperties(component)

        assertSame(transactionManager, component.nullableVar, "nullable var is injected")
        assertSame(transactionManager, component.readPrivate(), "private var is injected")
        assertSame(transactionManager, component.inheritedVar, "var declared on a superclass is injected")
        assertSame(transactionManager, component.lateinitVar, "lateinit var is injected")
        assertSame(alreadySet, component.preset, "an already-initialised property is left alone")
        assertNull(component.stringVar, "other types are never injected")
        assertEquals(null, component.readOnlyVal, "a val is not a mutable property and is not injected")
    }

    private companion object {
        const val ROUTE_PACKAGE = "katalyst.ditest.routechar"
        const val TABLE_PACKAGE = "katalyst.ditest.chartables"
    }
}

private open class InjectionBase : Component {
    var inheritedVar: DatabaseTransactionManager? = null
}

private class InjectionTargets : InjectionBase() {
    var nullableVar: DatabaseTransactionManager? = null
    private var privateVar: DatabaseTransactionManager? = null
    lateinit var lateinitVar: DatabaseTransactionManager
    var preset: DatabaseTransactionManager? = null
    var stringVar: String? = null
    val readOnlyVal: DatabaseTransactionManager? = null

    fun readPrivate(): DatabaseTransactionManager? = privateVar
}
