package io.github.darkryh.katalyst.di.internal

import io.github.darkryh.katalyst.core.exception.DependencyInjectionException
import io.github.darkryh.katalyst.di.test.TestBeanEngine
import kotlin.reflect.full.primaryConstructor
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * The reflective constructor invocation the exact-member fallback of a boot plan shares with the manual APIs:
 * unresolved optional parameters take their Kotlin default, unresolved nullable parameters are null, resolvable
 * ones come from the container and an unresolvable required one fails with the parameter named.
 */
class AutoBindingRegistrarParameterResolutionTest {
    private lateinit var engine: TestBeanEngine

    @BeforeTest
    fun setUp() {
        engine = TestBeanEngine()
        // The engine must be started before beans go into it, exactly as production bootstraps
        // the container before wiring: KatalystBeanEngineContract pins that for every engine.
        engine.start(emptyList(), allowOverrides = true)
        engine.registerInstance(ConstructorInjectedDependency("resolved"), ConstructorInjectedDependency::class)
    }

    @AfterTest
    fun tearDown() {
        engine.stop()
    }

    @Test
    fun `construction uses kotlin defaults for unresolved optional constructor parameters`() {
        val registrar = ReflectiveConstruction(engine)

        val instance = registrar.instantiate(ConstructorWithDefaultScalar::class)

        assertEquals(60, instance.intervalSeconds)
    }

    @Test
    fun `construction supplies null for unresolved nullable constructor parameters`() {
        val registrar = ReflectiveConstruction(engine)

        val instance = registrar.instantiate(ConstructorWithNullableDependency::class)

        assertNull(instance.optional)
    }

    @Test
    fun `construction injects direct dependencies through shared resolver`() {
        val registrar = ReflectiveConstruction(engine)

        val instance = registrar.instantiate(ConstructorWithDependency::class)

        assertEquals("resolved", instance.dependency.label)
    }

    @Test
    fun `construction fails clearly for required scalar constructor parameters`() {
        val registrar = ReflectiveConstruction(engine)

        val error = assertFailsWith<DependencyInjectionException> {
            registrar.instantiate(ConstructorWithRequiredScalar::class)
        }

        assertEquals(
            true,
            error.message.orEmpty().contains("parameter 'intervalSeconds'")
        )
    }
}

private class ConstructorInjectedDependency(val label: String)

private class ConstructorWithDependency(
    val dependency: ConstructorInjectedDependency
)

private class ConstructorWithDefaultScalar(
    val intervalSeconds: Int = 60
)

private class ConstructorWithNullableDependency(
    val optional: MissingConstructorDependency?
)

private class ConstructorWithRequiredScalar(
    val intervalSeconds: Int
)

private class MissingConstructorDependency

private class ReflectiveConstruction(private val engine: TestBeanEngine) {
    fun <T : Any> instantiate(target: kotlin.reflect.KClass<T>): T =
        io.github.darkryh.katalyst.di.invocation.CallableInvoker.callConstructor(
            constructor = checkNotNull(target.primaryConstructor),
            resolver = io.github.darkryh.katalyst.di.invocation.ParameterResolver(engine.container),
            ownerDescription = target.qualifiedName ?: "component",
        )
}
