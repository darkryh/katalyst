package io.github.darkryh.katalyst.scheduler.lifecycle

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.github.darkryh.katalyst.core.component.Service
import io.github.darkryh.katalyst.core.di.KatalystContainer
import io.github.darkryh.katalyst.core.di.KatalystContainerProvider
import io.github.darkryh.katalyst.di.aot.AotPlanAccess
import io.github.darkryh.katalyst.di.internal.ServiceRegistry
import io.github.darkryh.katalyst.discovery.model.SchedulerSection
import io.github.darkryh.katalyst.scheduler.exception.SchedulerInvocationException
import io.github.darkryh.katalyst.scheduler.linkedfixtures.AwaitingFailure
import io.github.darkryh.katalyst.scheduler.linkedfixtures.BridgeOnlyService
import io.github.darkryh.katalyst.scheduler.linkedfixtures.Count
import io.github.darkryh.katalyst.scheduler.linkedfixtures.ExtensionValueService
import io.github.darkryh.katalyst.scheduler.linkedfixtures.GenericOverride
import io.github.darkryh.katalyst.scheduler.linkedfixtures.JavaChild
import io.github.darkryh.katalyst.scheduler.linkedfixtures.Label
import io.github.darkryh.katalyst.scheduler.linkedfixtures.ManualService
import io.github.darkryh.katalyst.scheduler.linkedfixtures.OrderingService
import io.github.darkryh.katalyst.scheduler.linkedfixtures.Outer
import io.github.darkryh.katalyst.scheduler.linkedfixtures.PublicDefaults
import io.github.darkryh.katalyst.scheduler.linkedfixtures.SpecializedDefaults
import io.github.darkryh.katalyst.scheduler.linkedfixtures.SpecificReturn
import io.github.darkryh.katalyst.scheduler.linkedfixtures.UnlinkedManual
import io.github.darkryh.katalyst.scheduler.linkedfixtures.WithUnrelatedOverload
import io.github.darkryh.katalyst.scheduler.linkedfixtures.localAndAnonymousServices
import io.github.darkryh.katalyst.scheduler.service.SchedulerService
import kotlinx.coroutines.test.runTest
import org.slf4j.LoggerFactory
import kotlin.reflect.KClass
import kotlin.reflect.full.cast
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SchedulerLinkedBehaviorTest {
    private val observations = mutableListOf<String>()
    private val scheduler = SchedulerService()

    @AfterTest
    fun reset() {
        scheduler.close()
        ServiceRegistry.clear()
        AotPlanAccess.reset()
        KatalystContainerProvider.reset()
    }

    @Test
    fun `a bridge forwarding to a default body preserves that body even with an unrelated overload`() = runTest {
        val only = BridgeOnlyService(observations)
        val withOverload = WithUnrelatedOverload(observations)
        val generic = GenericOverride(observations)
        assertTrue(only.javaClass.declaredMethods.single { it.name == "ifaceJob" }.isBridge)
        assertTrue(generic.javaClass.declaredMethods.any { it.name == "job" && it.isBridge })
        val section = install(listOf(only, withOverload, generic), named = mapOf()).decoded
        SchedulerInitializer().onReady()
        assertEquals(listOf("interface:registered", "generic:registered", "overload:42", "interface:registered"), observations)
        assertEquals(1, section.services.single { it.type == generic.javaClass.name }.methods.size)
        assertTrue(section.services.single { it.type == only.javaClass.name }.methods.single().ref!!.owner.endsWith("/DefaultJobs"))
    }

    @Test
    fun `class files link Java supertypes extension receivers value classes defaults and handle subtypes`() = runTest {
        install(listOf(
            JavaChild(observations), ExtensionValueService(observations), PublicDefaults(observations), SpecificReturn(observations),
        ), named = mapOf("count" to Count(12), "label" to Label(null)))
        SchedulerInitializer().onReady()
        assertEquals(listOf("extension:registered:12:null:null", "java", "defaults:registered:23:registered", "subtype"), observations)
    }

    @Test
    fun `an inherited defaults bridge executes the type specialized override`() = runTest {
        install(listOf(SpecializedDefaults(observations)), binding = null)
        SchedulerInitializer().onReady()
        assertEquals(listOf("inherited:null"), observations)
    }

    @Test
    fun `overloads sharing a job name are invoked in JVM descriptor order`() = runTest {
        install(listOf(OrderingService(observations)))
        SchedulerInitializer().onReady()
        assertEquals(listOf("no args", "one arg:registered"), observations)
    }

    @Test
    fun `a protected suspend site reports the original failure after suspension and continues registration`() = runTest {
        install(listOf(AwaitingFailure(observations)))
        val failure = assertFailsWith<SchedulerInvocationException> { SchedulerInitializer().onReady() }
        assertContains(failure.message.orEmpty(), "AwaitingFailure.aFailAfterYield(): after suspension")
        assertEquals(listOf("after yield:7", "next"), observations)
    }

    @Test
    fun `known manual services outside DI roots are planned and every distinct live instance runs`() = runTest {
        val first = ManualService("first", observations)
        val second = ManualService("second", observations)
        ServiceRegistry.register(first)
        val plan = SchedulerPlanSupport.generate(emptyList(), listOf(first.javaClass.name), roots = listOf("elsewhere"))
        assertEquals(listOf(first.javaClass.name), plan.decoded.additionalCoverage)
        SchedulerPlanSupport.install(plan)
        useContainer(listOf(first, second))
        SchedulerInitializer().onReady()
        assertEquals(listOf("first", "second"), observations)
    }

    @Test
    fun `uncovered manual services warn with their names and the DSL remedy`() = runTest {
        val missed = UnlinkedManual(observations)
        val logger = LoggerFactory.getLogger("SchedulerInitializer") as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            SchedulerPlanSupport.install(SchedulerPlanSupport.generate(emptyList(), roots = listOf("elsewhere")))
            useContainer(listOf(missed))
            SchedulerInitializer().onReady()
            val message = appender.list.single { it.formattedMessage.contains("manually registered") }.formattedMessage
            assertContains(message, missed.javaClass.name)
            assertContains(message, "scheduler.jobs")
            assertTrue(observations.isEmpty())
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
    }

    @Test
    fun `sorting matches Kotlin for nested local and anonymous types and emitted bytes are deterministic`() {
        val services = listOf(Outer.Nested()) + localAndAnonymousServices() + BridgeOnlyService(observations)
        val names = services.map { it.javaClass.name }
        val first = SchedulerPlanSupport.generate(names)
        val second = SchedulerPlanSupport.generate(names.reversed())
        val rows = first.decoded.services.associateBy { it.type }
        for (service in services) {
            val type = service::class
            val row = rows.getValue(service.javaClass.name)
            assertEquals(type.qualifiedName ?: type.simpleName ?: "", row.sortKey)
            assertEquals(type.simpleName.toString(), row.simpleName)
        }
        assertContentEquals(first.section, second.section)
        assertEquals(first.classes.keys, second.classes.keys)
        first.classes.forEach { (name, bytes) -> assertContentEquals(bytes, second.classes.getValue(name)) }
    }

    @Test
    fun `invalid section counts duplicate indices and trailing bytes are rejected`() {
        val section = SchedulerPlanSupport.generate(listOf(BridgeOnlyService::class.java.name)).decoded
        val original = section.encode()
        assertFailsWith<IllegalArgumentException> { SchedulerSection.decode(original + 0.toByte()) }
        val hugeCoverage = section.copy(sitesClass = null, services = emptyList()).encode()
        // Four version bytes, then the presence flag for the absent class.
        hugeCoverage.fill(0x7f.toByte(), 5, 9)
        assertFailsWith<IllegalArgumentException> { SchedulerSection.decode(hugeCoverage) }
        val row = section.services.single()
        assertFailsWith<IllegalArgumentException> { SchedulerSection.decode(section.copy(services = listOf(row, row)).encode()) }
        val duplicateSite = row.copy(type = "different.Service")
        assertFailsWith<IllegalArgumentException> { SchedulerSection.decode(section.copy(services = listOf(row, duplicateSite)).encode()) }
        assertFailsWith<IllegalArgumentException> { SchedulerSection.decode(section.copy(sitesClass = null).encode()) }
        assertFalse(section.services.single().methods.isEmpty())
    }

    private fun install(
        services: List<Service>, named: Map<String, Any> = emptyMap(), binding: String? = "registered",
    ): SchedulerPlanSupport.Generated {
        useContainer(services, named, binding)
        return SchedulerPlanSupport.generate(services.map { it.javaClass.name }).also(SchedulerPlanSupport::install)
    }

    private fun useContainer(
        services: List<Service>, named: Map<String, Any> = emptyMap(), binding: String? = "registered",
    ) {
        KatalystContainerProvider.set(object : KatalystContainer {
            override fun <T : Any> get(type: KClass<T>, qualifier: String?): T =
                getOrNull(type, qualifier) ?: error("unbound type $type ($qualifier)")

            override fun <T : Any> getOrNull(type: KClass<T>, qualifier: String?): T? {
                val bean = if (qualifier != null) named[qualifier] else when (type) {
                    SchedulerService::class -> scheduler
                    String::class -> binding
                    else -> null
                }
                return bean?.let(type::cast)
            }

            override fun <T : Any> getAll(type: KClass<T>): List<T> =
                if (type == Service::class) services.map(type::cast) else emptyList()

            override fun contains(type: KClass<*>, qualifier: String?): Boolean = getOrNull(type, qualifier) != null
        })
    }
}
