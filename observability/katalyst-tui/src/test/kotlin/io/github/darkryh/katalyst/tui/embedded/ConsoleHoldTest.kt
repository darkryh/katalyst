package io.github.darkryh.katalyst.tui.embedded

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.encoder.PatternLayoutEncoder
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.Appender
import ch.qos.logback.core.ConsoleAppender
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConsoleHoldTest {
    private val context = LoggerFactory.getILoggerFactory() as LoggerContext
    private val root = context.getLogger(Logger.ROOT_LOGGER_NAME)
    private val log = LoggerFactory.getLogger("ConsoleHoldTest")
    private val console = ByteArrayOutputStream()
    private lateinit var originalOut: PrintStream
    private lateinit var originalAppenders: List<Appender<ILoggingEvent>>
    private var originalLevel: Level? = null

    @BeforeTest
    fun installConsole() {
        originalOut = System.out
        originalLevel = root.level
        originalAppenders = buildList { root.iteratorForAppenders().forEach(::add) }
        originalAppenders.forEach(root::detachAppender)
        System.setOut(PrintStream(console, true, Charsets.UTF_8))
        root.addAppender(consoleAppender())
        root.level = Level.INFO
    }

    @AfterTest
    fun restoreConsole() {
        root.detachAndStopAllAppenders()
        originalAppenders.forEach(root::addAppender)
        root.level = originalLevel
        System.setOut(originalOut)
    }

    @Test
    fun `nothing reaches the console while held and warnings print in order on release`() {
        log.info("before")
        val hold = assertNotNull(ConsoleHold.engage())

        log.info("quiet while held")
        log.warn("first warning")
        log.error("an error")
        log.warn("second warning")
        assertEquals("INFO before\n", printed())
        assertEquals(Level.WARN, root.level)

        hold.release()

        assertEquals(
            "INFO before\nWARN first warning\nERROR an error\nWARN second warning\n",
            printed(),
        )
        assertEquals(Level.INFO, root.level)
        log.info("after")
        assertTrue(printed().endsWith("INFO after\n"), "the console appender is attached again")
    }

    @Test
    fun `release is idempotent`() {
        val hold = assertNotNull(ConsoleHold.engage())
        log.warn("held once")
        hold.release()
        hold.release()
        assertEquals("WARN held once\n", printed())
        assertEquals(1, buildList { root.iteratorForAppenders().forEach(::add) }.size)
    }

    @Test
    fun `only the newest events are kept and the dropped count is reported`() {
        val hold = assertNotNull(ConsoleHold.engage(capacity = 2))
        log.warn("one")
        log.warn("two")
        log.warn("three")
        hold.release()
        val lines = printed().lines().filter { it.isNotBlank() }
        assertTrue(lines.first().startsWith("WARN 1 earlier console message(s) were dropped"), lines.first())
        assertEquals(listOf("WARN two", "WARN three"), lines.drop(1))
    }

    @Test
    fun `without a console appender on the root logger nothing is engaged`() {
        root.detachAndStopAllAppenders()
        assertNull(ConsoleHold.engage())
        assertFalse(root.level == Level.WARN)
    }

    private fun printed(): String = console.toString(Charsets.UTF_8).replace("\r\n", "\n")

    private fun consoleAppender(): ConsoleAppender<ILoggingEvent> = ConsoleAppender<ILoggingEvent>().apply {
        context = this@ConsoleHoldTest.context
        encoder = PatternLayoutEncoder().apply {
            context = this@ConsoleHoldTest.context
            pattern = "%level %msg%n"
            start()
        }
        start()
    }
}
