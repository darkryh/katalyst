package io.github.darkryh.katalyst.scheduler.lifecycle

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.github.darkryh.katalyst.core.component.Service
import io.github.darkryh.katalyst.core.di.KatalystContainer
import io.github.darkryh.katalyst.core.di.KatalystContainerProvider
import io.github.darkryh.katalyst.di.aot.AotPlanAccess
import io.github.darkryh.katalyst.golden.assertDiscoveryGolden
import io.github.darkryh.katalyst.di.internal.ServiceRegistry
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import io.github.darkryh.katalyst.discovery.model.SchedulerSection
import io.github.darkryh.katalyst.scheduler.lifecycle.planfixtures.Dependency
import io.github.darkryh.katalyst.scheduler.service.SchedulerService
import kotlinx.coroutines.test.runTest
import org.slf4j.LoggerFactory
import java.time.ZoneId
import kotlin.reflect.KClass
import kotlin.reflect.full.cast
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The scheduler's boot-plan section against the scheduler's own runtime discovery: the same candidates, verdicts,
 * rejections, warnings, invocation order and registered jobs, direct call sites for the shapes they cover, and the
 * dynamic path for everything else.
 */
class SchedulerAotPlanTest {
    private val loggers = listOf("SchedulerInitializer", "io.github.darkryh.katalyst.scheduler.service.SchedulerService")
        .map { LoggerFactory.getLogger(it) as Logger }
    private val appender = ListAppender<ILoggingEvent>()
    private val previous = mutableMapOf<Logger, Level?>()
    private val container = RecordingContainer()

    @BeforeTest
    fun setUp() {
        KatalystContainerProvider.set(container)
        ServiceRegistry.clear()
        appender.list.clear()
        appender.start()
        loggers.forEach {
            previous[it] = it.level
            it.level = Level.DEBUG
            it.addAppender(appender)
        }
    }

    @AfterTest
    fun tearDown() {
        loggers.forEach {
            it.detachAppender(appender)
            it.level = previous[it]
        }
        appender.stop()
        container.scheduler.close()
        AotPlanAccess.reset()
        ServiceRegistry.clear()
        KatalystContainerProvider.reset()
    }

    /** Beans the call sites can resolve, recording each request (type, qualifier) in order. */
    private class RecordingContainer : KatalystContainer {
        val requests = mutableListOf<Pair<String, String?>>()
        val scheduler = SchedulerService()
        private val beans: Map<KClass<*>, Any> = mapOf(SchedulerService::class to scheduler, Dependency::class to Dependency("plain"))
        private val named = mapOf("special" to Dependency("special"))

        override fun <T : Any> get(type: KClass<T>, qualifier: String?): T {
            requests += type.java.name to qualifier
            val bean = if (qualifier != null) named[qualifier] else beans[type]
            return type.cast(bean ?: error("No bean registered for ${type.qualifiedName} ($qualifier)"))
        }

        override fun <T : Any> getOrNull(type: KClass<T>, qualifier: String?): T? = runCatching { get(type, qualifier) }.getOrNull()
        override fun <T : Any> getAll(type: KClass<T>): List<T> = emptyList()
        override fun contains(type: KClass<*>, qualifier: String?): Boolean = type in beans
    }

    private val planFixtures = "io.github.darkryh.katalyst.scheduler.lifecycle.planfixtures."

    private fun fixtureTypes(): List<Class<*>> = SchedulerPlanSupport.serviceClasses { it.startsWith(planFixtures) }
        .map { Class.forName(it) }

    private fun newService(type: Class<*>): Service =
        type.getDeclaredConstructor().apply { isAccessible = true }.newInstance() as Service

    /** Everything observable about one boot of the scheduler hook over [types]. */
    private data class Observed(val logs: List<String>, val failure: String?, val requests: List<Pair<String, String?>>) {
        fun snapshot(): String = buildString {
            appendLine("# scheduler boot v1")
            appendLine("failure $failure")
            appendLine("events")
            val systemZone = ZoneId.systemDefault().id
            logs.forEach { appendLine("  ${it.replace(", timezone: $systemZone, tags:", ", timezone: <system-default>, tags:")}") }
            appendLine("container lookups")
            requests.forEach { (key, qualifier) -> appendLine("  $key qualifier=$qualifier") }
        }
    }

    private fun observe(types: List<Class<*>>, plan: SchedulerPlanSupport.Generated?): Observed {
        ServiceRegistry.clear()
        appender.list.clear()
        container.requests.clear()
        if (plan != null) SchedulerPlanSupport.install(plan) else AotPlanAccess.reset()
        types.forEach { ServiceRegistry.register(newService(it)) }
        var failure: String? = null
        kotlinx.coroutines.runBlocking {
            try {
                SchedulerInitializer().onReady()
            } catch (error: Exception) {
                failure = "${error.javaClass.name}: ${error.message}"
            }
        }
        val logs = appender.list.filter { it.level.isGreaterOrEqual(Level.INFO) || it.formattedMessage.startsWith("Invoking scheduler") }
            .map { "${it.level} ${it.loggerName.substringAfterLast('.')} ${it.formattedMessage}" }
        return Observed(logs, failure, container.requests.toList())
    }

    @Test
    fun `the planned boot is observably identical to the dynamic one over every fixture`() {
        val types = fixtureTypes()
        assertTrue(types.size >= 8, "fixtures missing: $types")
        val plan = SchedulerPlanSupport.generate(types.map { it.name })
        val dynamic = observe(types, null)
        val planned = observe(types, plan)
        assertEquals(dynamic, planned)
        assertDiscoveryGolden("scheduler-boot", dynamic.snapshot())
        assertDiscoveryGolden("scheduler-boot", planned.snapshot())
        // The scenario is only meaningful if it really covers accepted jobs, rejections and a failure.
        assertTrue(dynamic.logs.any { it.contains("Scheduling cron task 'plan.public'") }, dynamic.logs.toString())
        assertTrue(dynamic.logs.any { it.contains("not registered") && it.contains("private") }, dynamic.logs.toString())
        assertTrue(dynamic.logs.any { it.contains("not registered") && it.contains("does not reach") }, dynamic.logs.toString())
    }

    @Test
    fun `planned services skip reflection and the dynamic path serves classes outside the plan`() {
        val types = fixtureTypes()
        val inPlan = types.filter { it.simpleName != "OutsideThePlanService" }
        val plan = SchedulerPlanSupport.generate(inPlan.map { it.name })
        val everything = observe(types, SchedulerPlanSupport.generate(types.map { it.name }))
        val mixed = observe(types, plan)
        assertEquals(everything.logs.filter { !it.contains("Scheduler discovery") }, mixed.logs.filter { !it.contains("Scheduler discovery") })
        assertTrue(mixed.logs.any { it.contains("Scheduling cron task 'plan.outside'") }, "the dynamic path must still register it")
        val debug = appender.list.first { it.formattedMessage.startsWith("Scheduler discovery:") }.formattedMessage
        assertEquals("Scheduler discovery: ${inPlan.size} service(s) from the boot plan, 1 dynamic", debug)
    }

    @Test
    fun `an unusable section falls back to runtime discovery with a warning`() {
        val types = fixtureTypes()
        val plan = SchedulerPlanSupport.generate(types.map { it.name })
        val dynamic = observe(types, null)
        AotPlanAccess.installForTesting(mapOf(SchedulerSection.ID to byteArrayOf(1, 2, 3)), javaClass.classLoader)
        ServiceRegistry.clear()
        appender.list.clear()
        container.requests.clear()
        types.forEach { ServiceRegistry.register(newService(it)) }
        kotlinx.coroutines.runBlocking { runCatching { SchedulerInitializer().onReady() } }
        val logs = appender.list.filter { it.level.isGreaterOrEqual(Level.INFO) }.map { "${it.level} ${it.loggerName.substringAfterLast('.')} ${it.formattedMessage}" }
        assertTrue(logs.any { it.startsWith("WARN") && it.contains("Scheduler plan section is unusable") }, logs.toString())
        assertEquals(dynamic.logs.filterNot { it.startsWith("DEBUG") }.filterNot { it.contains("Scheduler plan section") },
            logs.filterNot { it.contains("Scheduler plan section") })
        assertNotEquals(0, plan.decoded.services.size)
    }

    @Test
    fun `public services get direct call sites and others stay reflective`() {
        val types = fixtureTypes()
        val plan = SchedulerPlanSupport.generate(types.map { it.name })
        val byType = plan.decoded.services.associateBy { it.type }
        val direct = byType.getValue(planFixtures + "ParameterisedService").methods.associateBy { it.name }
        assertTrue(direct.getValue("withDependencies").site >= 0)
        assertTrue(direct.getValue("suspending").let { it.site >= 0 && it.suspend })
        assertEquals(listOf("io.github.darkryh.katalyst.scheduler.lifecycle.planfixtures.Dependency", "io.github.darkryh.katalyst.scheduler.lifecycle.planfixtures.Dependency"),
            direct.getValue("withDependencies").parameters.map { it.type })
        assertEquals(listOf(null, "special"), direct.getValue("withDependencies").parameters.map { it.qualifier })
        assertEquals(listOf(false, true), direct.getValue("withDependencies").parameters.map { it.nullable })
        assertEquals(PlanFormat.NO_CALL_SITE, direct.getValue("withDefault").site, "a Kotlin default stays reflective")
        assertEquals(PlanFormat.NO_CALL_SITE, byType.getValue(planFixtures + "InternalVisibilityService").methods.single { it.name == "protectedJob" }.site)
        val privateMethod = byType.getValue(planFixtures + "RejectedService").methods.single { it.name == "hidden" }
        assertTrue(privateMethod.isPrivate)
        assertEquals(PlanFormat.NO_CALL_SITE, privateMethod.site)
        assertNotEquals(null, plan.decoded.sitesClass)
    }

    @Test
    fun `the discovery comparison tool finds no difference between the plan and runtime discovery`() {
        val types = fixtureTypes()
        val plan = SchedulerPlanSupport.generate(types.map { it.name })
        val notes = mutableListOf<String>()
        val issues = SchedulerPlanDiscoveryCheck().compare(plan.section, mapOf("services" to types)) { notes += it }
        assertEquals(emptyList(), issues)
        assertTrue(notes.first().contains("service(s) planned"), notes.toString())
    }
}
