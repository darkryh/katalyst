package io.github.darkryh.katalyst.di.internal

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.github.darkryh.katalyst.di.aot.LoadedPlan
import io.github.darkryh.katalyst.di.test.TestBeanEngine
import org.slf4j.LoggerFactory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Checks the fatal failures of table registration from a boot plan and their diagnostics. */
class AutoBindingRegistrarTableDiscoveryLoggingTest {

    private lateinit var engine: TestBeanEngine
    private lateinit var registrarLogger: Logger
    private lateinit var appender: ListAppender<ILoggingEvent>
    private var previousLevel: Level? = null

    @BeforeTest
    fun setUp() {
        engine = TestBeanEngine()
        // The engine must be started before beans go into it, exactly as production bootstraps
        // the container before wiring: KatalystBeanEngineContract pins that for every engine.
        engine.start(emptyList(), allowOverrides = true)
        registrarLogger = LoggerFactory.getLogger("AutoBindingRegistrar") as Logger
        previousLevel = registrarLogger.level
        registrarLogger.level = Level.DEBUG
        appender = ListAppender<ILoggingEvent>().apply { start() }
        registrarLogger.addAppender(appender)
    }

    @AfterTest
    fun tearDown() {
        registrarLogger.detachAppender(appender)
        appender.stop()
        registrarLogger.level = previousLevel
        TableRegistry.reset()
        engine.stop()
    }

    @Test
    fun `table registration errors abort component startup`() {
        val failingEngine = object : io.github.darkryh.katalyst.di.feature.KatalystBeanEngine by engine {
            override fun registerInstance(
                instance: Any,
                primaryType: kotlin.reflect.KClass<*>,
                secondaryTypes: List<kotlin.reflect.KClass<*>>,
                qualifier: String?,
            ) {
                error("table registration rejected")
            }
        }
        val plan = LoadedPlan.load(listOf("katalyst.ditest.validtable"))
        val error = kotlin.test.assertFailsWith<io.github.darkryh.katalyst.di.exception.KatalystDIException> {
            ComponentRegistrationOrchestrator(engine.container, failingEngine).registerPlan(plan, emptySet())
        }
        assertTrue(error.message.orEmpty().contains("table discovery and registration"))
        kotlin.test.assertEquals("table registration rejected", error.cause?.message)
    }

    @Test
    fun `a table whose constructor throws aborts discovery and is reported at WARN`() {
        val registrar = AutoBindingRegistrar(container = engine.container, beanEngine = engine)

        val error = kotlin.test.assertFailsWith<IllegalStateException> {
            registrar.registerPlannedTables(LoadedPlan.load(listOf("katalyst.ditest.tables")))
        }
        assertTrue(error.cause?.message.orEmpty().contains("column 'name' is declared twice"))

        val warning = assertNotNull(
            appender.list.singleOrNull { it.level == Level.WARN },
            "a discovered table that cannot be instantiated must be reported at WARN, got: " +
                "${appender.list.map { "${it.level}: ${it.formattedMessage}" }}",
        )
        assertTrue(
            warning.formattedMessage.contains("katalyst.ditest.tables.ExplodingTable"),
            "the warning must name the table class: ${warning.formattedMessage}",
        )
        assertTrue(
            warning.throwableProxy.message.contains("column 'name' is declared twice"),
            "the warning must carry the constructor's own reason, not the reflection wrapper's " +
                "null message: ${warning.formattedMessage}",
        )
        assertTrue(
            warning.formattedMessage.contains("schema"),
            "the warning must say what the consequence is: ${warning.formattedMessage}",
        )
    }

    @Test
    fun `an abstract table base is not part of the plan and registering the concrete tables stays quiet`() {
        val plan = LoadedPlan.load(listOf("katalyst.ditest.validtable"))
        assertTrue(
            plan.data.tables.none { it.endsWith("AbstractBaseTable") },
            "a shared abstract table base is a normal declaration shape and is never linked: ${plan.data.tables}",
        )
        assertTrue(plan.data.tables.any { it.endsWith("RegistrationProbeTable") }, "the concrete table is linked: ${plan.data.tables}")

        AutoBindingRegistrar(container = engine.container, beanEngine = engine).registerPlannedTables(plan)

        assertTrue(
            appender.list.none { it.level == Level.WARN || it.level == Level.ERROR },
            "registering concrete tables must not warn: ${appender.list.map { "${it.level}: ${it.formattedMessage}" }}",
        )
    }
}
