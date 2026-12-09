package io.github.darkryh.katalyst.testing.core.testplan

import io.github.darkryh.katalyst.discovery.model.PlanFormat
import io.github.darkryh.katalyst.testing.core.katalystTestEnvironment
import io.github.darkryh.katalyst.testing.core.secondarytypes.PaymentGateway
import java.io.DataInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A suite boots through the test plan its build linked for its own launch, and every boot selects the part of that
 * plan it asks for. These run in strict mode, so a boot that did not find a plan would fail rather than scan.
 */
class TestPlanSelectionTest {
    private val base = "io.github.darkryh.katalyst.testing.core.secondarytypes"
    private val appA = "$base.appa"
    private val appB = "$base.appb"

    private fun gatewayProvider(configure: io.github.darkryh.katalyst.testing.core.KatalystTestEnvironmentBuilder.() -> Unit): String? =
        katalystTestEnvironment {
            configure()
            disableScheduler()
        }.use { it.container.getOrNull(PaymentGateway::class)?.provider }

    @Test
    fun `the first plan on the class path is the suite's test plan and the build runs strict`() {
        val resource = checkNotNull(javaClass.classLoader.getResource(PlanFormat.RESOURCE))
        val plan = resource.openStream().buffered().use { PlanFormat.read(DataInputStream(it)) }
        assertTrue(plan.testPlan, "the plan a test boots on must be a test plan")
        assertNull(plan.mainClass, "a test plan is not bound to an entry point")
        assertEquals("true", System.getProperty("katalyst.aot.strict"), "test tasks run without a discovery fallback")
        assertTrue(plan.roots.any { it == "io.github.darkryh.katalyst.testing.core" }, "coverage is derived from the module's outputs: ${plan.roots}")
    }

    @Test
    fun `a boot selects the packages it names from the plan's coverage`() {
        assertEquals("stripe", gatewayProvider { scan(appA) })
        assertEquals("paypal", gatewayProvider { scan(appB) })
    }

    @Test
    fun `scan accepts an iterable and a spread like the vararg form`() {
        assertEquals("stripe", gatewayProvider { scan(listOf(appA)) })
        val packages = arrayOf(appB)
        assertEquals("paypal", gatewayProvider { scan(*packages) })
    }

    @Test
    fun `a parent package selects its sub-packages`() {
        // Both applications under one root claim the gateway: the collision proves both were selected.
        val failure = assertFailsWith<Throwable> { gatewayProvider { scan(base) } }
        assertTrue(
            generateSequence(failure) { it.cause }.any { it.message.orEmpty().contains("Secondary type binding collision") },
            failure.toString(),
        )
    }

    @Test
    fun `an environment without scan roots boots with nothing discovered`() {
        assertNull(gatewayProvider { })
    }

    @Test
    fun `a root outside the plan's coverage names the packages the plan covers`() {
        val failure = assertFailsWith<Throwable> { gatewayProvider { scan("not.covered.by.any.plan") } }
        val message = generateSequence(failure) { it.cause }.mapNotNull { it.message }.joinToString(" | ")
        assertTrue("outside test plan coverage" in message && "io.github.darkryh.katalyst.testing.core" in message, message)
    }
}
