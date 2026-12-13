package katalyst.ditestchecks

import io.github.darkryh.katalyst.core.di.KatalystContainer
import io.github.darkryh.katalyst.di.aot.LoadedPlan
import io.github.darkryh.katalyst.di.aot.validateLinkedDependencies
import io.github.darkryh.katalyst.di.error.MissingDependencyError
import io.github.darkryh.katalyst.di.error.SecondaryTypeBindingError
import io.github.darkryh.katalyst.di.error.WellKnownPropertyError
import io.github.darkryh.katalyst.di.exception.FatalDependencyValidationException
import io.github.darkryh.katalyst.di.test.TestContainer
import io.github.darkryh.katalyst.discovery.model.ClasspathSeal
import io.github.darkryh.katalyst.discovery.model.PlanComponent
import io.github.darkryh.katalyst.discovery.model.PlanData
import io.github.darkryh.katalyst.discovery.model.PlanDependency
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import io.github.darkryh.katalyst.discovery.model.PlanLinking
import io.github.darkryh.katalyst.transactions.manager.DatabaseTransactionManager
import katalyst.ditest.probes.ExternalDependency
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Dependency validation of a linked plan: live probes run in occurrence order, a probe that fails is probed again at
 * the next occurrence, and the report names every missing contract the plan could not satisfy.
 */
class LinkedDependencyValidationTest {
    private val repeated = listOf(optionalConsumer, requiredConsumer)

    @Test
    fun `an optional probe can throw before the required occurrence resolves`() {
        val probes = RecordingProbes { _, attempt -> if (attempt == 1) error("initial provider failure") else true }
        linked(repeated).validateLinkedDependencies(probes, emptySet())
        assertEquals(listOf<Pair<KClass<*>, String?>>(ExternalDependency::class to null, ExternalDependency::class to null), probes.calls)
    }

    @Test
    fun `persistent provider failure reports the required occurrence after probing both`() {
        val probes = RecordingProbes { _, _ -> error("persistent provider failure") }
        val failure = assertFailsWith<FatalDependencyValidationException> {
            linked(repeated).validateLinkedDependencies(probes, emptySet())
        }
        assertEquals(RequiredConsumer::class, failure.validationErrors.filterIsInstance<MissingDependencyError>().single().component)
        assertEquals(2, probes.calls.size)
    }

    @Test
    fun `missing interfaces resolved aliases and a live transaction manager are reported together`() {
        val probes = RecordingProbes { type, _ -> type == DatabaseTransactionManager::class || type == ExternalDependency::class }
        val failure = assertFailsWith<FatalDependencyValidationException> {
            linked(listOf(mixedConsumer, providesAlias)).validateLinkedDependencies(probes, emptySet())
        }
        assertEquals(Missing::class, failure.validationErrors.filterIsInstance<MissingDependencyError>().single().requiredType)
        assertEquals(Missing::class, failure.validationErrors.filterIsInstance<SecondaryTypeBindingError>().single().requiredType)
        assertEquals("manager", failure.validationErrors.filterIsInstance<WellKnownPropertyError>().single().propertyName)
    }

    @Test
    fun `a fully satisfied plan passes without failures`() {
        val probes = RecordingProbes { _, _ -> true }
        linked(listOf(optionalConsumer, requiredConsumer)).validateLinkedDependencies(probes, emptySet())
        assertTrue(probes.calls.isNotEmpty())
    }

    private fun linked(rows: List<PlanComponent>): LoadedPlan {
        val linked = PlanLinking.link(rows, emptyList())
        // This plan was not generated, so it has no registry.
        return object : LoadedPlan(
            PlanData(
                emptyList(), Runtime.version().feature(), ClasspathSeal("", emptyList()),
                mapOf("components" to rows.map { it.name }), linked.components,
                linked.order, emptyList(), emptyList(), emptyList(),
            ),
            javaClass.classLoader,
        ) {
            override fun type(name: String): KClass<*> = Class.forName(name, false, loader).kotlin
        }
    }

    private class RecordingProbes(private val provider: (KClass<*>, Int) -> Boolean) :
        KatalystContainer by TestContainer() {
        val calls = mutableListOf<Pair<KClass<*>, String?>>()

        override fun contains(type: KClass<*>, qualifier: String?): Boolean {
            calls += type to qualifier
            return provider(type, calls.size)
        }
    }


    private companion object {
        val optionalConsumer = PlanComponent(
            OptionalConsumer::class.java.name, emptyList(), emptyList(), emptyList(), true, true,
            listOf(PlanDependency(ExternalDependency::class.java.name, "dependency", null, true, true, true)),
            null, PlanFormat.NO_CALL_SITE, null, false,
        )
        val requiredConsumer = PlanComponent(
            RequiredConsumer::class.java.name, emptyList(), emptyList(), emptyList(), true, true,
            listOf(PlanDependency(ExternalDependency::class.java.name, "dependency", null, false, false, true)),
            null, PlanFormat.NO_CALL_SITE, null, false,
        )
        val providesAlias = PlanComponent(
            ProvidesAlias::class.java.name, emptyList(), listOf(Alias::class.java.name), emptyList(), true, true,
            emptyList(), null, PlanFormat.NO_CALL_SITE, null, false,
        )
        val mixedConsumer = PlanComponent(
            MixedConsumer::class.java.name, emptyList(), emptyList(), emptyList(), true, true,
            listOf(
                PlanDependency(Missing::class.java.name, "missing", null, false, false, true),
                PlanDependency(Alias::class.java.name, "alias", null, false, false, true),
                PlanDependency(ExternalDependency::class.java.name, "external", null, false, false, true),
                PlanDependency(DatabaseTransactionManager::class.java.name, "manager", null, false, true, true, property = true),
            ),
            null, PlanFormat.NO_CALL_SITE, null, true,
        )
    }

    class OptionalConsumer(val dependency: ExternalDependency? = null)
    class RequiredConsumer(val dependency: ExternalDependency)
    interface Alias
    interface Missing
    class ProvidesAlias : Alias
    class MixedConsumer(val missing: Missing, val alias: Alias, val external: ExternalDependency) {
        lateinit var manager: DatabaseTransactionManager
    }
}
