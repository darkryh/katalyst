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
 * Keeps console logging off the terminal while the embedded inspector owns it, without losing it.
 *
 * The inspector redraws in place by moving the cursor up a known number of rows, so a single line
 * printed by anything else shifts every later frame down and leaves stale rows behind (the
 * duplicated banner rows). Lowering the console to WARN was not enough: warnings logged during
 * boot still landed on the dashboard. While engaged, the root logger's console appenders are
 * swapped for a bounded in-memory hold; INFO stays quiet as before, WARN and ERROR are kept, and
 * [Engaged.release] puts the console back and prints what was held, in order, once the terminal is
 * handed back.
 *
 * Only logback is supported: with any other SLF4J binding (or no console appender on the root
 * logger) [engage] returns null and logging is left untouched.
 */
internal object ConsoleHold {
    /** Default number of held events; older ones are dropped and counted once it fills. */
    const val CAPACITY: Int = 1_000

    fun engage(capacity: Int = CAPACITY): Engaged? = runCatching {
        Class.forName("ch.qos.logback.classic.LoggerContext")
        LogbackConsoleHold.engage(capacity)
    }.getOrNull()

    /** An engaged hold. [release] is idempotent and safe from any thread, including shutdown hooks. */
    interface Engaged {
        fun release()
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
        return object : ConsoleHold.Engaged {
            private var released = false

            @Synchronized
            override fun release() {
                if (released) return
                released = true
                consoles.forEach(root::addAppender)
                root.detachAppender(hold)
                hold.stop()
                root.level = previousLevel
                val (events, dropped) = hold.drain()
                if (dropped > 0) {
                    LoggerFactory.getLogger("KatalystTui").warn(
                        "{} earlier console message(s) were dropped while the inspector owned the terminal",
                        dropped,
                    )
                }
                events.forEach { event -> consoles.forEach { it.doAppend(event) } }
            }
        }
    }
}

/** Collects events in arrival order, keeping the newest [capacity] of them. */
private class HoldingAppender(private val capacity: Int) : AppenderBase<ILoggingEvent>() {
    private val events = ArrayDeque<ILoggingEvent>()
    private var dropped = 0

    @Synchronized
    override fun append(event: ILoggingEvent) {
        // Freeze the event: the caller's thread name, MDC and formatted message must survive until
        // it is printed, possibly from another thread much later.
        event.prepareForDeferredProcessing()
        if (events.size == capacity) {
            events.removeFirst()
            dropped++
        }
        events.addLast(event)
    }

    @Synchronized
    fun drain(): Pair<List<ILoggingEvent>, Int> = (events.toList() to dropped).also {
        events.clear()
        dropped = 0
    }
}
