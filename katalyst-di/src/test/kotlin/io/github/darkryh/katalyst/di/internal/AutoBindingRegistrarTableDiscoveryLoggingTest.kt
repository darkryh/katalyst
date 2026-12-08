package io.github.darkryh.katalyst.di.internal

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.github.darkryh.katalyst.di.test.TestBeanEngine
import org.slf4j.LoggerFactory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Checks fatal config and table discovery failures and their diagnostics. */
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
    fun `config discovery errors abort startup and are logged with their cause`() {
        val logger = LoggerFactory.getLogger("ComponentRegistrationOrchestrator") as Logger
        val configEvents = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(configEvents)
        val thread = Thread.currentThread()
        val original = thread.contextClassLoader
        val failure = IllegalStateException("config scan failure")
        try {
            thread.contextClassLoader = object : ClassLoader(original) {
                override fun getResources(name: String): java.util.Enumeration<java.net.URL> {
                    if (Thread.currentThread().stackTrace.any { it.className.endsWith(".ConfigBinder") }) {
                        throw failure
                    }
                    return super.getResources(name)
                }
            }
            val error = kotlin.test.assertFailsWith<io.github.darkryh.katalyst.di.exception.KatalystDIException> {
                ComponentRegistrationOrchestrator(
                    engine.container, engine, arrayOf("katalyst.ditest.confignotfound"),
                ).registerAllWithValidation()
            }
            assertTrue(error.message.orEmpty().contains("Configuration type discovery failed"))
            kotlin.test.assertSame(failure, error.cause?.cause)
            assertTrue(configEvents.list.any { it.level == Level.WARN && it.throwableProxy != null })
        } finally {
            thread.contextClassLoader = original
            logger.detachAppender(configEvents)
            configEvents.stop()
        }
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
        val error = kotlin.test.assertFailsWith<io.github.darkryh.katalyst.di.exception.KatalystDIException> {
            ComponentRegistrationOrchestrator(
                engine.container, failingEngine, arrayOf("katalyst.ditest.validtable"),
            ).registerAllWithValidation()
        }
        assertTrue(error.message.orEmpty().contains("table discovery and registration"))
        kotlin.test.assertEquals("table registration rejected", error.cause?.message)
    }

    @Test
    fun `a table whose constructor throws aborts discovery and is reported at WARN`() {
        val registrar = AutoBindingRegistrar(
            container = engine.container,
            beanEngine = engine,
            scanPackages = arrayOf("katalyst.ditest.tables"),
        )

        val error = kotlin.test.assertFailsWith<IllegalStateException> { registrar.registerTables() }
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
    fun `an abstract table base stays routine at DEBUG`() {
        val registrar = AutoBindingRegistrar(
            container = engine.container,
            beanEngine = engine,
            scanPackages = arrayOf("katalyst.ditest.validtable"),
        )

        registrar.registerTables()

        assertTrue(
            appender.list.any {
                it.level == Level.DEBUG &&
                    it.formattedMessage.contains("katalyst.ditest.validtable.AbstractBaseTable")
            },
            "a shared abstract table base is a normal declaration shape and must not warn: " +
                "${appender.list.map { "${it.level}: ${it.formattedMessage}" }}",
        )
        assertTrue(
            appender.list.none {
                it.level == Level.WARN && it.formattedMessage.contains("AbstractBaseTable")
            },
            "an abstract base must not be reported as a broken table: " +
                "${appender.list.map { "${it.level}: ${it.formattedMessage}" }}",
        )
    }

}
