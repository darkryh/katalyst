package katalyst.ditestchecks

import io.github.darkryh.katalyst.core.di.KatalystContainer
import io.github.darkryh.katalyst.di.analysis.DependencyAnalyzer
import io.github.darkryh.katalyst.di.analysis.DependencySource
import io.github.darkryh.katalyst.di.aot.LoadedPlan
import io.github.darkryh.katalyst.di.aot.validateLinkedDependencies
import io.github.darkryh.katalyst.di.error.MissingDependencyError
import io.github.darkryh.katalyst.di.error.SecondaryTypeBindingError
import io.github.darkryh.katalyst.di.error.WellKnownPropertyError
import io.github.darkryh.katalyst.di.exception.FatalDependencyValidationException
import io.github.darkryh.katalyst.di.test.TestContainer
import io.github.darkryh.katalyst.di.validation.DependencyValidator
import io.github.darkryh.katalyst.discovery.model.ClasspathSeal
import io.github.darkryh.katalyst.discovery.model.PlanComponent
import io.github.darkryh.katalyst.discovery.model.PlanData
import io.github.darkryh.katalyst.discovery.model.PlanDependency
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import io.github.darkryh.katalyst.discovery.model.PlanLinking
import io.github.darkryh.katalyst.transactions.manager.DatabaseTransactionManager
import katalyst.ditest.probes.ExternalDependency
import kotlin.jvm.javaObjectType
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class LinkedDependencyValidationTest {
    private val repeated = linkedMapOf("components" to linkedSetOf(OptionalConsumer::class, RequiredConsumer::class))

    @Test
    fun `an optional probe can throw before the required occurrence resolves`() {
        val actual = RecordingProbes { _, attempt -> if (attempt == 1) error("initial provider failure") else true }
        linked(repeated).validateLinkedDependencies(actual, emptySet())
        val legacy = RecordingProbes { _, attempt -> if (attempt == 1) error("initial provider failure") else true }
        assertTrue(legacyErrors(repeated, legacy).validationErrors.isEmpty())
        assertEquals(legacy.calls, actual.calls)
        assertEquals(listOf<Pair<KClass<*>, String?>>(ExternalDependency::class to null, ExternalDependency::class to null), actual.calls)
    }

    @Test
    fun `persistent provider failure reports the required occurrence after probing both`() {
        val failure = checkFailure(repeated) { _, _ -> error("persistent provider failure") }
        assertEquals(RequiredConsumer::class, failure.validationErrors.filterIsInstance<MissingDependencyError>().single().component)
    }

    @Test
    fun `missing interfaces resolved aliases and a live transaction manager match the complete legacy report`() {
        val categories = linkedMapOf("components" to linkedSetOf(MixedConsumer::class, ProvidesAlias::class))
        val failure = checkFailure(categories) { type, _ ->
            type == DatabaseTransactionManager::class || type == ExternalDependency::class
        }
        assertEquals(Missing::class, failure.validationErrors.filterIsInstance<MissingDependencyError>().single().requiredType)
        assertEquals(Missing::class, failure.validationErrors.filterIsInstance<SecondaryTypeBindingError>().single().requiredType)
        assertEquals("manager", failure.validationErrors.filterIsInstance<WellKnownPropertyError>().single().propertyName)
    }

    private fun checkFailure(
        categories: Map<String, Set<KClass<*>>>,
        provider: (KClass<*>, Int) -> Boolean,
    ): FatalDependencyValidationException {
        val actual = RecordingProbes(provider)
        val legacy = RecordingProbes(provider)
        val failure = assertFailsWith<FatalDependencyValidationException> {
            linked(categories).validateLinkedDependencies(actual, emptySet())
        }
        assertEquals(legacyErrors(categories, legacy).generateDetailedReport(), failure.generateDetailedReport())
        assertEquals(legacy.calls, actual.calls)
        return failure
    }

    private fun legacyErrors(categories: Map<String, Set<KClass<*>>>, container: KatalystContainer) =
        FatalDependencyValidationException(
            DependencyValidator(DependencyAnalyzer(categories, container, emptyArray()).buildGraph()).validateAll().errors,
            categories,
        )

    private fun linked(categories: Map<String, Set<KClass<*>>>): LoadedPlan {
        val graph = DependencyAnalyzer(categories, TestContainer(), emptyArray()).buildGraph()
        val linked = PlanLinking.link(graph.nodes.values.map { node ->
            PlanComponent(
                node.type.java.name, emptyList(), node.secondaryTypes.map { it.java.name }, emptyList(),
                true, node.isInstantiable,
                node.dependencies.map {
                    PlanDependency(it.type.javaObjectType.name, it.parameterName, it.qualifierName, it.isOptional,
                        false, true, it.source == DependencySource.WELL_KNOWN_PROPERTY)
                },
                null, PlanFormat.NO_CALL_SITE, null, false,
            )
        }, emptyList())
        return LoadedPlan(
            PlanData(
                emptyList(), Runtime.version().feature(), ClasspathSeal("", emptyList()),
                categories.mapValues { (_, values) -> values.map { it.java.name } }, linked.components,
                linked.order, emptyList(), emptyList(), emptyList(),
            ),
            javaClass.classLoader,
        )
    }

    private class RecordingProbes(private val provider: (KClass<*>, Int) -> Boolean) :
        KatalystContainer by TestContainer() {
        val calls = mutableListOf<Pair<KClass<*>, String?>>()

        override fun contains(type: KClass<*>, qualifier: String?): Boolean {
            calls += type to qualifier
            return provider(type, calls.size)
        }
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
