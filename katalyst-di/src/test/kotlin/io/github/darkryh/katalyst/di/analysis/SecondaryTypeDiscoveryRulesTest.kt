package io.github.darkryh.katalyst.di.analysis

import io.github.darkryh.katalyst.core.component.Component
import io.github.darkryh.katalyst.core.component.Service
import io.github.darkryh.katalyst.di.test.TestBeanEngine
import io.github.darkryh.katalyst.repositories.CrudRepository
import java.io.Serializable
import kotlin.reflect.KClass
import kotlin.reflect.jvm.jvmErasure
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Pins the secondary-type computation (the interfaces a component also binds as) against the
 * kotlin-reflect formula it replaced (`supertypes`, erased, interfaces only, minus the reserved
 * framework markers) over a range of component shapes.
 */
class SecondaryTypeDiscoveryRulesTest {
    private lateinit var engine: TestBeanEngine

    @BeforeTest
    fun setUp() {
        engine = TestBeanEngine()
        engine.start(emptyList(), allowOverrides = true)
    }

    @AfterTest
    fun tearDown() {
        engine.stop()
    }

    private val shapes: List<KClass<*>> = listOf(
        NoInterfaces::class,
        OneInterface::class,
        TwoInterfacesInOrder::class,
        GenericInterface::class,
        InheritedFromAbstractBase::class,
        InterfaceChain::class,
        ServiceWithContract::class,
        ComparableAndSerializable::class,
        DelegatingImpl::class,
        RunnableImpl::class,
        JavaStyleCollection::class,
        FunInterfaceImpl::class,
        ReadOnlyListImpl::class,
        DirectListImpl::class,
        MutableListImpl::class,
        MutableMapImpl::class,
        IterableWithContract::class,
    )

    @Test
    fun `secondary types match the kotlin-reflect supertype formula`() {
        val graph = DependencyAnalyzer(
            discoveredTypes = mapOf("all" to shapes.toSet()),
            container = engine.container,
            scanPackages = emptyArray(),
        ).buildGraph()

        shapes.forEach { shape ->
            assertEquals(legacySecondaryTypes(shape), graph.nodes.getValue(shape).secondaryTypes, shape.simpleName)
        }
    }

    private fun legacySecondaryTypes(type: KClass<*>): List<KClass<*>> {
        // Identical to the analyzer's reserved set, including its `kotlinx.serialization.Serializable`.
        val reserved = setOf(
            Any::class,
            Component::class,
            Service::class,
            CrudRepository::class,
            Comparable::class,
            kotlinx.serialization.Serializable::class,
        )
        return type.supertypes
            .map { it.jvmErasure }
            .filter { it != type && it != Any::class && it.java.isInterface && it !in reserved }
    }
}

private interface ContractA
private interface ContractB
private interface Generic<T>
private interface Parent
private interface Child : Parent
private fun interface Fun { fun run() }

private class NoInterfaces
private class OneInterface : ContractA
private class TwoInterfacesInOrder : ContractB, ContractA
private class GenericInterface : Generic<String>
private abstract class Base : ContractA
private class InheritedFromAbstractBase : Base(), ContractB
private class InterfaceChain : Child
private class ServiceWithContract : Service, ContractA
private class ComparableAndSerializable : Comparable<ComparableAndSerializable>, Serializable, ContractA {
    override fun compareTo(other: ComparableAndSerializable): Int = 0
}
private class DelegatingImpl(contract: ContractA) : ContractA by contract
private class RunnableImpl : Runnable, ContractB { override fun run() = Unit }
private abstract class JavaStyleCollection : AbstractList<String>(), ContractA
private class FunInterfaceImpl : Fun { override fun run() = Unit }
private class ReadOnlyListImpl : AbstractList<String>() {
    override val size: Int = 0
    override fun get(index: Int): String = throw IndexOutOfBoundsException()
}
private abstract class DirectListImpl : List<String>, ContractA
private abstract class MutableListImpl : MutableList<String>, ContractB
private abstract class MutableMapImpl : MutableMap<String, String>
private class IterableWithContract : Iterable<String>, ContractA {
    override fun iterator(): Iterator<String> = emptyList<String>().iterator()
}
