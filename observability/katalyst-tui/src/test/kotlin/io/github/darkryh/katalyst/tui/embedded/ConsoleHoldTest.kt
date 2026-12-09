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
import kotlin.test.assertSame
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
    fun `nothing reaches the console while held`() {
        log.info("before")
        assertNotNull(ConsoleHold.engage())

        log.info("quiet while held")
        log.warn("a warning")
        log.error("an error")

        assertEquals("INFO before\n", printed())
        assertEquals(Level.WARN, root.level)
    }

    @Test
    fun `the inspector can read held warnings and errors in order`() {
        val hold = assertNotNull(ConsoleHold.engage())
        assertSame(hold, ConsoleHold.current)

        log.info("not kept")
        log.warn("checksum defaults to id")
        log.error("boom {}", 42)

        val recent = hold.recent()
        assertEquals(listOf("WARN" to "checksum defaults to id", "ERROR" to "boom 42"), recent.map { it.level to it.message })
        assertEquals("ConsoleHoldTest", recent.first().logger)
        assertTrue(recent.all { it.epochMs > 0 })
    }

    @Test
    fun `detach restores the console and prints held errors only, never held warnings`() {
        val hold = assertNotNull(ConsoleHold.engage())
        log.warn("checksum defaults to id")
        log.error("an error")

        hold.detach()

        assertEquals("ERROR an error\n", printed())
        assertEquals(Level.INFO, root.level)
        log.info("console is back")
        assertEquals("ERROR an error\nINFO console is back\n", printed())
    }

    @Test
    fun `shutdown keeps shutdown chatter off the terminal but still shows errors`() {
        val hold = assertNotNull(ConsoleHold.engage())
        log.warn("checksum defaults to id")
        log.error("boot failed")

        hold.shutdown()

        // What the user saw after quitting: DI and pool INFO lines, the migration warning.
        log.info("Stopping Katalyst DI")
        log.info("katalyst-pool - Shutdown completed.")
        log.warn("late warning")
        log.error("late error")
        assertEquals("ERROR boot failed\nERROR late error\n", printed())
    }

    @Test
    fun `endings are idempotent and exclusive`() {
        val hold = assertNotNull(ConsoleHold.engage())
        log.error("once")

        hold.shutdown()
        hold.shutdown()
        hold.detach()

        assertEquals("ERROR once\n", printed())
        log.info("still quiet: shutdown won")
        assertEquals("ERROR once\n", printed())
    }

    @Test
    fun `only the newest events are kept`() {
        val hold = assertNotNull(ConsoleHold.engage(capacity = 2))
        log.error("e1")
        log.error("e2")
        log.error("e3")

        assertEquals(listOf("e2", "e3"), hold.recent().map { it.message })
        hold.detach()
        assertEquals("ERROR e2\nERROR e3\n", printed())
    }

    @Test
    fun `without a console appender on the root logger nothing is engaged`() {
        root.detachAndStopAllAppenders()

        assertNull(ConsoleHold.engage())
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
