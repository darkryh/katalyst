package io.github.darkryh.katalyst.tui.embedded

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.Appender
import ch.qos.logback.core.AppenderBase
import ch.qos.logback.core.ConsoleAppender
import org.slf4j.Logger
import org.slf4j.LoggerFactory

/**
 * Keeps console logging off the terminal while the embedded inspector owns it.
 *
 * The inspector redraws in place by moving the cursor up a known number of rows, so a single line
 * printed by anything else shifts every later frame down and leaves stale rows behind (the
 * duplicated banner rows). While engaged, the root logger's console appenders are swapped for a
 * bounded in-memory hold and the root level is raised to WARN: INFO stays quiet, and warnings and
 * errors are kept so the inspector can show them ([Engaged.recent]).
 *
 * Handing the terminal back never dumps the session's log on the user:
 *  - [Engaged.detach] (`/exit`, or the inspector failed): the console comes back at its previous
 *    level; of the held lines only errors are printed.
 *  - [Engaged.shutdown] (quit, Ctrl+C, a failed boot — the JVM is exiting): the console stays
 *    detached, so shutdown chatter never reaches the terminal; held errors are printed, and any
 *    error logged from then on still goes straight to the console. A failed boot stays visible.
 *
 * Only logback is supported: with any other SLF4J binding (or no console appender on the root
 * logger) [engage] returns null and logging is left untouched.
 */
internal object ConsoleHold {
    /** Default number of held events; older ones are dropped and counted once it fills. */
    const val CAPACITY: Int = 1_000

    /** The hold engaged by this process, for the inspector to read; null when none is. */
    @Volatile
    var current: Engaged? = null
        private set

    fun engage(capacity: Int = CAPACITY): Engaged? = runCatching {
        Class.forName("ch.qos.logback.classic.LoggerContext")
        LogbackConsoleHold.engage(capacity)
    }.getOrNull()?.also { current = it }

    /** One held log line, free of logback types. */
    data class HeldLine(val epochMs: Long, val level: String, val logger: String, val message: String)

    /** An engaged hold. Both endings are idempotent, exclusive and safe from any thread, including shutdown hooks. */
    interface Engaged {
        /** Warnings and errors held so far, oldest first. */
        fun recent(): List<HeldLine>

        /** The inspector closed but the process keeps running: restore the console, print held errors only. */
        fun detach()

        /** The JVM is exiting: keep the console quiet, print held errors, let later errors through. */
        fun shutdown()
    }
}

private object LogbackConsoleHold {
    fun engage(capacity: Int): ConsoleHold.Engaged? {
        val context = LoggerFactory.getILoggerFactory() as? LoggerContext ?: return null
        val root = context.getLogger(Logger.ROOT_LOGGER_NAME)
        val consoles = buildList<Appender<ILoggingEvent>> {
            root.iteratorForAppenders().forEach { if (it is ConsoleAppender<*>) add(it) }
        }
        if (consoles.isEmpty()) return null
        val previousLevel: Level? = root.level
        val hold = HoldingAppender(capacity).apply {
            this.context = context
            name = "katalyst-tui-console-hold"
            start()
        }
        root.addAppender(hold)
        consoles.forEach(root::detachAppender)
        root.level = Level.WARN

        fun printErrors(events: List<ILoggingEvent>) =
            events.filter { it.level.isGreaterOrEqual(Level.ERROR) }
                .forEach { event -> consoles.forEach { it.doAppend(event) } }

        return object : ConsoleHold.Engaged {
            private var ended = false

            override fun recent(): List<ConsoleHold.HeldLine> = hold.snapshot().map {
                ConsoleHold.HeldLine(it.timeStamp, it.level.levelStr, it.loggerName, it.formattedMessage)
            }

            @Synchronized
            override fun detach() {
                if (ended) return
                ended = true
                consoles.forEach(root::addAppender)
                root.detachAppender(hold)
                hold.stop()
                root.level = previousLevel
                printErrors(hold.drain())
            }

            @Synchronized
            override fun shutdown() {
                if (ended) return
                ended = true
                // From here on the hold forwards errors straight to the console and drops the rest.
                printErrors(hold.passErrorsTo(consoles))
            }
        }
    }
}

/** Collects events in arrival order, keeping the newest [capacity] of them. */
private class HoldingAppender(private val capacity: Int) : AppenderBase<ILoggingEvent>() {
    private val events = ArrayDeque<ILoggingEvent>()
    private var errorSink: List<Appender<ILoggingEvent>>? = null

    @Synchronized
    override fun append(event: ILoggingEvent) {
        errorSink?.let { sink ->
            if (event.level.isGreaterOrEqual(Level.ERROR)) sink.forEach { it.doAppend(event) }
            return
        }
        // Freeze the event: the caller's thread name, MDC and formatted message must survive until
        // it is read, possibly from another thread much later.
        event.prepareForDeferredProcessing()
        if (events.size == capacity) events.removeFirst()
        events.addLast(event)
    }

    @Synchronized
    fun snapshot(): List<ILoggingEvent> = events.toList()

    @Synchronized
    fun drain(): List<ILoggingEvent> = events.toList().also { events.clear() }

    /** Switches to pass-through for errors and returns what was held until now. */
    @Synchronized
    fun passErrorsTo(sink: List<Appender<ILoggingEvent>>): List<ILoggingEvent> {
        errorSink = sink
        return drain()
    }
}
