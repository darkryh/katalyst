package io.github.darkryh.katalyst.tui.ui

import com.github.ajalt.mordant.rendering.TextStyle
import io.github.darkryh.dispatch.theme.DispatchTheme
import io.github.darkryh.katalyst.telemetry.model.TelemetrySnapshot
import java.util.Locale

/**
 * What the inspector saw while it ran, kept so a goodbye summary can be printed after the terminal
 * UI has closed (its view model is gone by then). The poll loop calls [observe] with every snapshot.
 */
object SessionLedger {
    @Volatile
    var last: TelemetrySnapshot? = null
        private set

    @Volatile
    var peakHeapBytes: Long = 0
        private set

    fun observe(snapshot: TelemetrySnapshot) {
        last = snapshot
        snapshot.health.jvm?.heapUsedBytes?.let { if (it > peakHeapBytes) peakHeapBytes = it }
    }

    internal fun reset() {
        last = null
        peakHeapBytes = 0
    }
}

/** How the session ended, which decides the summary's headline. */
enum class SessionEnding {
    /** The server was shut down (Ctrl+C in the embedded inspector, or `/shutdown`). */
    SERVER_STOPPED,

    /** Only the inspector closed; the server keeps running. */
    INSPECTOR_CLOSED,
}

/** A plain-language session summary: a headline and a few short lines, each with a [Tone]. */
data class Goodbye(val headline: String, val tone: Tone, val lines: List<Line>, val closing: String) {
    data class Line(val text: String, val tone: Tone)
}

/**
 * Turns the last snapshot into a short summary anyone can read: what the server did while it ran,
 * in everyday words, with the numbers that matter and nothing else. Sections with no activity are
 * left out, so a quiet run gives a short summary. Null when the inspector never saw a backend.
 */
fun goodbyeOf(
    snapshot: TelemetrySnapshot?,
    ending: SessionEnding,
    peakHeapBytes: Long = 0,
    nowEpochMs: Long = snapshot?.capturedAtEpochMs ?: 0,
): Goodbye? {
    snapshot ?: return null
    val app = displayAppName(snapshot.meta.appName)
    val ranFor = (nowEpochMs - snapshot.meta.startedAtEpochMs).coerceAtLeast(0)
    val headline = when (ending) {
        SessionEnding.SERVER_STOPPED -> "$app stopped after running for ${formatDuration(ranFor)}"
        SessionEnding.INSPECTOR_CLOSED -> "Inspector closed — $app has been running for ${formatDuration(ranFor)}"
    }

    val lines = buildList {
        snapshot.boot?.actualWallClockMs?.let { add(Goodbye.Line("Started in ${formatSeconds(it)}", Tone.INFO)) }
        requestsLine(snapshot)?.let(::add)
        databaseLine(snapshot)?.let(::add)
        jobsLine(snapshot)?.let(::add)
        eventsLine(snapshot)?.let(::add)
        webSocketsLine(snapshot)?.let(::add)
        memoryLine(snapshot, peakHeapBytes)?.let(::add)
    }
    val worst = lines.map { it.tone }.let { tones ->
        when {
            Tone.BAD in tones -> Tone.BAD
            Tone.WARN in tones -> Tone.WARN
            else -> Tone.OK
        }
    }
    val closing = when (ending) {
        SessionEnding.SERVER_STOPPED -> "Goodbye — thanks for building with Katalyst."
        SessionEnding.INSPECTOR_CLOSED ->
            "It is still serving${serverUrlOf(snapshot)?.let { " at $it" } ?: ""}. See you next time."
    }
    return Goodbye(headline, worst, lines, closing)
}

private fun requestsLine(s: TelemetrySnapshot): Goodbye.Line? {
    val http = s.http ?: return null
    if (http.totalRequests == 0L) return Goodbye.Line("No web requests came in", Tone.NEUTRAL)
    val serverErrors = http.statusClassCounts["5xx"] ?: 0
    val all = http.perRoute.firstOrNull { it.template == "(all requests)" }
    val speed = all?.takeIf { it.count > 0 }?.let { " · usually answered in ${formatMs(it.p50Ms.toLong())}" }.orEmpty()
    val answered = "Answered ${count(http.totalRequests)} ${noun(http.totalRequests, "web request")}"
    return if (serverErrors == 0L) {
        Goodbye.Line("$answered · none failed on the server$speed", Tone.OK)
    } else {
        Goodbye.Line("$answered · ${count(serverErrors)} failed on the server$speed", Tone.BAD)
    }
}

private fun databaseLine(s: TelemetrySnapshot): Goodbye.Line? {
    val tx = s.transactions ?: return null
    // `failed` is reported as rolledBack + timedOut, so it is not added again.
    val problems = tx.rolledBack + tx.timedOut
    if (tx.committed == 0L && problems == 0L) return null
    val total = tx.committed + problems
    val worked = "Worked with the database ${count(total)} ${noun(total, "time")}"
    return when {
        tx.timedOut > 0 ->
            Goodbye.Line("$worked · ${count(tx.timedOut)} took too long and ${if (tx.timedOut == 1L) "was" else "were"} cancelled", Tone.BAD)
        tx.rolledBack > 0 ->
            Goodbye.Line("$worked · ${count(tx.rolledBack)} undone after an error, so nothing was left half-saved", Tone.WARN)
        else -> Goodbye.Line("$worked · every one completed", Tone.OK)
    }
}

private fun jobsLine(s: TelemetrySnapshot): Goodbye.Line? {
    val jobs = s.scheduler?.jobs.orEmpty()
    val runs = jobs.sumOf { it.runCount }
    if (runs == 0L) return null
    val failed = jobs.sumOf { it.failureCount + it.timeoutCount }
    val ran = "Ran scheduled jobs ${count(runs)} ${noun(runs, "time")}"
    return if (failed == 0L) Goodbye.Line("$ran · all succeeded", Tone.OK)
    else Goodbye.Line("$ran · ${count(failed)} failed", Tone.BAD)
}

private fun eventsLine(s: TelemetrySnapshot): Goodbye.Line? {
    val events = s.events ?: return null
    if (events.totalPublished == 0L) return null
    val sent = "Sent ${count(events.totalPublished)} ${noun(events.totalPublished, "event")} between parts of the app"
    return when {
        events.handlersFailed + events.asyncFailures > 0 ->
            Goodbye.Line("$sent · ${count(events.handlersFailed + events.asyncFailures)} could not be handled", Tone.BAD)
        events.deadEvents > 0 -> Goodbye.Line("$sent · ${count(events.deadEvents)} had nothing listening", Tone.WARN)
        else -> Goodbye.Line("$sent · all handled", Tone.OK)
    }
}

private fun webSocketsLine(s: TelemetrySnapshot): Goodbye.Line? {
    val ws = s.webSockets ?: return null
    if (ws.opened == 0L) return null
    val opened = "Held ${count(ws.opened)} live ${noun(ws.opened, "connection")} (WebSockets)"
    return if (ws.handlerErrors > 0) Goodbye.Line("$opened · ${count(ws.handlerErrors)} ended with an error", Tone.WARN)
    else Goodbye.Line(opened, Tone.OK)
}

private fun memoryLine(s: TelemetrySnapshot, peakHeapBytes: Long): Goodbye.Line? {
    val used = s.health.jvm?.heapUsedBytes ?: return null
    val peak = maxOf(peakHeapBytes, used)
    return Goodbye.Line("Memory: ${formatBytes(used)} in use at the end, ${formatBytes(peak)} at the busiest", Tone.INFO)
}

private fun serverUrlOf(s: TelemetrySnapshot): String? {
    val http = s.http ?: return null
    if (http.port <= 0) return null
    val host = when (val raw = http.host?.trim().orEmpty()) {
        "", "0.0.0.0", "::", "[::]", "0:0:0:0:0:0:0:0" -> "localhost"
        else -> raw
    }
    return "http://$host:${http.port}"
}

/**
 * The summary as terminal text: the headline in its tone colour, one line per fact with its tone
 * glyph, and a closing line. [width] caps every line so nothing wraps; [theme] null gives plain text.
 */
fun renderGoodbye(goodbye: Goodbye, theme: DispatchTheme?, width: Int = 100): String {
    fun paint(text: String, style: TextStyle?) = if (theme == null || style == null) text else style(text)
    fun fit(text: String, room: Int) = if (text.length <= room) text else text.take((room - 1).coerceAtLeast(0)) + "…"
    val toneStyle: (Tone) -> TextStyle? = { tone -> theme?.toneStyle(tone) }
    val room = (width - 4).coerceAtLeast(20)
    return buildString {
        appendLine()
        appendLine("  " + paint("◆ ", theme?.accent) + paint(fit(goodbye.headline, room - 2), toneStyle(goodbye.tone)))
        appendLine()
        goodbye.lines.forEach { line ->
            val glyph = line.tone.glyph.ifEmpty { "·" }
            appendLine("    " + paint(glyph, toneStyle(line.tone)) + " " + paint(fit(line.text, room - 4), theme?.primary))
        }
        appendLine()
        appendLine("  " + paint(fit(goodbye.closing, room), theme?.muted))
        appendLine()
    }
}

/** `45 s`, `12 min 4 s`, `3 h 2 min`, `2 days 4 h`. */
internal fun formatDuration(ms: Long): String {
    val s = ms / 1000
    return when {
        s < 60 -> "$s s"
        s < 3_600 -> "${s / 60} min ${s % 60} s"
        s < 86_400 -> "${s / 3_600} h ${(s % 3_600) / 60} min"
        else -> "${s / 86_400} ${if (s / 86_400 == 1L) "day" else "days"} ${(s % 86_400) / 3_600} h"
    }
}

private fun formatSeconds(ms: Long): String = if (ms < 1_000) "$ms ms" else "%.1f s".format(Locale.ROOT, ms / 1000.0)

private fun count(n: Long): String = "%,d".format(Locale.ROOT, n)

private fun noun(n: Long, one: String): String = if (n == 1L) one else one + "s"

/**
 * Prints the goodbye summary for this session to the terminal the inspector just released. Called
 * after the Dispatch UI has exited, so it lands in normal scrollback and stays readable. Does
 * nothing if the inspector never attached to a backend.
 */
fun printGoodbye(ending: SessionEnding) {
    val goodbye = goodbyeOf(SessionLedger.last, ending, SessionLedger.peakHeapBytes, System.currentTimeMillis()) ?: return
    runCatching {
        val terminal = com.github.ajalt.mordant.terminal.Terminal()
        val colour = terminal.terminalInfo.ansiLevel != com.github.ajalt.mordant.rendering.AnsiLevel.NONE
        terminal.rawPrint(goodbyeOutput(goodbye, colour, terminal.size.width))
    }
}

/**
 * What [printGoodbye] writes. On a real terminal it first clears the visible screen, so the
 * inspector's last frame does not linger above the summary — the summary is all that is left on
 * screen. Scrollback is kept (only the visible screen is cleared). Plain output gets no codes.
 */
internal fun goodbyeOutput(goodbye: Goodbye, interactive: Boolean, width: Int): String =
    if (interactive) CLEAR_VISIBLE_SCREEN + renderGoodbye(goodbye, DispatchTheme.Dark, width).removePrefix("\n")
    else renderGoodbye(goodbye, theme = null, width = width)

/** Cursor home, then erase the visible screen (ED 2) — not the scrollback (ED 3). */
internal const val CLEAR_VISIBLE_SCREEN = "\u001B[H\u001B[2J"

/** Set when `/shutdown` confirmed the backend stopped, so the summary says so. */
@Volatile
internal var backendStoppedByInspector: Boolean = false

/**
 * What the footer says after the first Ctrl+C, while Dispatch waits for the second one. Embedded,
 * quitting the inspector stops the server it runs in, so the hint says that plainly.
 */
internal fun exitConfirmHint(embedded: Boolean): String =
    if (embedded) "Press Ctrl+C again to stop the server and quit" else "Press Ctrl+C again to close the inspector"
