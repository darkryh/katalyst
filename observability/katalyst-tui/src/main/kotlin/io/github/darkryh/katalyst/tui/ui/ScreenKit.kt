package io.github.darkryh.katalyst.tui.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import com.github.ajalt.mordant.rendering.TextStyle
import io.github.darkryh.dispatch.layout.Arrangement
import io.github.darkryh.dispatch.layout.Column
import io.github.darkryh.dispatch.layout.Row
import io.github.darkryh.dispatch.modifier.Modifier
import io.github.darkryh.dispatch.modifier.fillMaxWidth
import io.github.darkryh.dispatch.modifier.weight
import io.github.darkryh.dispatch.runtime.LocalExitPromptState
import io.github.darkryh.dispatch.runtime.LocalHibernation
import io.github.darkryh.dispatch.runtime.requireDispatchScope
import io.github.darkryh.dispatch.theme.DispatchTheme
import io.github.darkryh.dispatch.widget.FilterableTableState
import io.github.darkryh.dispatch.widget.Panel
import io.github.darkryh.dispatch.widget.Text
import io.github.darkryh.dispatch.widget.TextOverflow
import io.github.darkryh.dispatch.widget.rememberTableState
import io.github.darkryh.katalyst.tui.embedded.EmbeddedTuiSession
import io.github.darkryh.katalyst.tui.viewmodel.InspectorUiState
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * The shared "Drill Deck" screen kit. Every subsystem screen is built from the same four pieces so
 * the whole inspector answers to ONE keyboard model (type to filter · ↑↓ move · Enter drill ·
 * Esc back):
 *
 *  - [SubScreen]     — 2-row header: accent title + tagline, then the screen's headline numbers
 *                      as chips. First-glance answer to "is this subsystem healthy?".
 *  - master table    — each screen's own FilterableTable of its entities (jobs, routes, keys…).
 *  - [ContextPanel]  — a bordered detail card that FOLLOWS the highlighted table row live
 *                      (via FilterableTableState.selectedItem), so selection IS inspection.
 *  - [SubFooter]     — one hint line + the heap gauge (rendered by Main, not the screens).
 *
 * Frame-budget rule (CRITICAL): Dispatch paints inline with absolute cursor rows — any frame
 * taller than the terminal corrupts. Screens size their tables/panels from [subBodyRows] and
 * degrade (drop the context panel first, then shrink the table) instead of overflowing.
 */

/** Fixed rows Main.kt spends around a subsystem screen: chrome(2) + dividers(2) + footer(1). */
private const val GLOBAL_CHROME_ROWS = 5

/** Rows [SubScreen] itself spends before the body: title line + chip line. */
private const val SUB_HEADER_ROWS = 2

/** Rows a subsystem screen's body may fill below the [SubScreen] header. Never exceed this. */
@Composable
fun subBodyRows(): Int {
    val scope = requireDispatchScope()
    return scope.terminalHeight - bannerRows(scope.terminalHeight) - GLOBAL_CHROME_ROWS - SUB_HEADER_ROWS
}

/**
 * Standard subsystem screen frame: `▍Title  Tagline` on one row, headline [stats] as
 * tone-coloured chips on the next (a stat starting with `✗`/`⚠`/`✓` is red/amber/green, see
 * [chipOf]), then the body. Costs exactly [SUB_HEADER_ROWS] rows above the body.
 */
@Composable
fun SubScreen(
    title: String,
    tagline: String,
    stats: List<String>,
    theme: DispatchTheme,
    body: @Composable () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(0)) {
        Row(modifier = Modifier.fillMaxWidth()) {
            Text("▍$title", style = theme.accent)
            Text("  ${sentenceCase(tagline)}", style = theme.muted, modifier = Modifier.weight(1f), maxLines = 1)
        }
        if (stats.isNotEmpty()) StatusChips(stats.map(::chipOf)) else Text("", maxLines = 1)
        body()
    }
}

/**
 * The detail card that follows the master table's highlighted row. Border costs 2 rows; keep
 * `2 + content rows` inside the screen's height budget.
 */
@Composable
fun ContextPanel(
    title: String,
    theme: DispatchTheme,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Panel(title = sentenceCase(title), titleStyle = theme.secondary, modifier = modifier) {
        Column(verticalArrangement = Arrangement.spacedBy(0)) { content() }
    }
}

/** One `label   value` detail row inside a [ContextPanel]; the value clips with an ellipsis. */
@Composable
fun FieldLine(
    label: String,
    value: String,
    theme: DispatchTheme,
    valueStyle: TextStyle? = null,
    labelWidth: Int = 14,
) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Text(sentenceCase(label).padEnd(labelWidth).take(labelWidth), style = theme.muted)
        Text(value, style = valueStyle ?: theme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/**
 * Formerly a "not instrumented yet, shown as zero" line. Every metric the inspector shows is now
 * measured, so this renders nothing; it stays only so a screen can mark where a gap used to be.
 */
@Suppress("UNUSED_PARAMETER")
@Composable
fun NotInstrumentedNote(what: String, theme: DispatchTheme) = Unit

/** The subsystem-screen footer: one hint line + the heap gauge. The command prompt lives ONLY on the dashboard. */
@Composable
fun SubFooter(
    state: InspectorUiState,
    theme: DispatchTheme,
    // Advertises ← rather than Esc: both pop, but ← is the native terminal gesture and the pair
    // reads as one model (Enter descends, ← ascends). Esc keeps working, unadvertised. Length is
    // deliberate — at 80 columns the footer leaves ~46 cells beside the heap gauge, and this string
    // puts "← back" exactly inside that budget, where the old "Esc back" was clipped mid-token.
    hint: String = SUB_FOOTER_HINT,
) {
    Row(modifier = Modifier.fillMaxWidth()) {
        val hibernating = LocalHibernation.current?.isHibernating == true
        if (LocalExitPromptState.current.isArmed) {
            Text(exitConfirmHint(EmbeddedTuiSession.embedded), style = theme.warning, modifier = Modifier.weight(1f), maxLines = 1)
        } else if (hibernating) {
            Text(HIBERNATION_HINT, style = theme.warning, modifier = Modifier.weight(1f), maxLines = 1)
        } else {
            Text(hint, style = theme.muted, modifier = Modifier.weight(1f), maxLines = 1)
        }
        Text(heapGauge(state, showBar = requireDispatchScope().terminalWidth >= HEAP_BAR_MIN_WIDTH), style = theme.muted)
    }
}

/** Sub-screen footer hint; with the bar-less heap gauge it fits an 80-column terminal. */
internal const val SUB_FOOTER_HINT = "Type to filter · ↑↓ move · ← back · Ctrl+C quit"

/**
 * Footer bar shown while Dispatch hibernates the idle inspector: the poll is paused, the frame is
 * frozen as-is, and the backend is completely unaffected. Any keypress wakes and resumes.
 * Kept short: it shares the footer row with the heap gauge and must NEVER wrap — a frozen frame
 * that grows a row would breach the height budget.
 */
internal const val HIBERNATION_HINT = "⏾ Idle — refreshing every 5 s · any key wakes"

/**
 * Heap gauge: `Heap ███░░░░░ 45 MB of 59 MB`, or without the bar ([showBar] false) where the footer
 * is short of room. Measured against the heap the JVM has actually committed, not its far-off
 * maximum (6 GB on a laptop), which kept the bar at 0% forever.
 */
internal fun heapGauge(state: InspectorUiState, showBar: Boolean = true): String {
    val jvm = state.snapshot?.health?.jvm ?: return "Heap —"
    val committed = jvm.heapCommittedBytes.takeIf { it > 0 } ?: jvm.heapMaxBytes
    if (committed <= 0L) return "Heap —"
    val sizes = "${formatBytes(jvm.heapUsedBytes)} of ${formatBytes(committed)}"
    if (!showBar) return "Heap $sizes"
    val ratio = (jvm.heapUsedBytes.toDouble() / committed.toDouble()).coerceIn(0.0, 1.0)
    val filled = (ratio * HEAP_BAR_CELLS).toInt().coerceIn(0, HEAP_BAR_CELLS)
    return "Heap ${"█".repeat(filled)}${"░".repeat(HEAP_BAR_CELLS - filled)} $sizes"
}

/** Terminals narrower than this drop the heap bar so the footer hint is never cut. */
internal const val HEAP_BAR_MIN_WIDTH = 100

/**
 * A byte count as people read it: `512 B`, `1.2 KB`, `34 MB`, `1.5 GB` (binary multiples, the way
 * the JVM counts memory). One decimal below 10 of a unit, whole numbers above.
 */
internal fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val units = listOf("KB", "MB", "GB", "TB")
    var value = bytes / 1024.0
    var unit = 0
    while (value >= 1024 && unit < units.lastIndex) {
        value /= 1024
        unit++
    }
    val number = if (value < 10) "%.1f".format(java.util.Locale.ROOT, value).removeSuffix(".0") else value.toLong().toString()
    return "$number ${units[unit]}"
}

private const val HEAP_BAR_CELLS = 8

/* ── formatting helpers shared by the screens ────────────────────────────────────────────── */

/** `348 ms`, `2.4 s`, or `3m 12s`. */
internal fun formatMs(ms: Long): String = when {
    ms < 1_000 -> "$ms ms"
    ms < 60_000 -> "%.1f s".format(ms / 1000.0)
    else -> "${ms / 60_000}m ${(ms % 60_000) / 1000}s"
}

/** Local wall-clock `HH:mm:ss` of an epoch instant. */
internal fun formatClock(epochMs: Long): String =
    Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()).toLocalTime().format(CLOCK)

/** `12s ago`, `4m ago`, `2h ago` relative to [nowMs]; "—" for null. */
internal fun formatAgo(nowMs: Long, epochMs: Long?): String {
    epochMs ?: return "—"
    val s = ((nowMs - epochMs) / 1000).coerceAtLeast(0)
    return when {
        s < 60 -> "${s}s ago"
        s < 3_600 -> "${s / 60}m ago"
        else -> "${s / 3_600}h ago"
    }
}

/** Countdown to a future instant: `38s`, `2m 10s`, `now`; "—" for null. */
internal fun formatCountdown(nowMs: Long, epochMs: Long?): String {
    epochMs ?: return "—"
    val s = (epochMs - nowMs) / 1000
    return when {
        s <= 0 -> "now"
        s < 60 -> "${s}s"
        else -> "${s / 60}m ${s % 60}s"
    }
}

private val CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss")

/**
 * Greedy word-wrap honoring embedded newlines, capped at [maxLines] (last line ellipsized when
 * content is dropped). For multi-line detail text (failure messages, stack traces) in panels.
 */
internal fun wrapText(text: String, width: Int, maxLines: Int): List<String> {
    if (width <= 1 || maxLines <= 0) return emptyList()
    val out = ArrayList<String>(maxLines)
    outer@ for (raw in text.trim().split('\n')) {
        var line = StringBuilder()
        for (word in raw.trim().split(' ')) {
            val fits = line.isEmpty() || line.length + 1 + word.length <= width
            if (fits) {
                if (line.isNotEmpty()) line.append(' ')
                line.append(word.take(width))
            } else {
                out.add(line.toString()); line = StringBuilder(word.take(width))
                if (out.size == maxLines) break@outer
            }
        }
        if (line.isNotEmpty()) { out.add(line.toString()); if (out.size == maxLines) break@outer }
    }
    if (out.size == maxLines && out.last().length >= width - 1) {
        out[out.lastIndex] = out.last().take(width - 1) + "…"
    }
    return out
}

/**
 * The tables on screen, so Escape can clear a typed filter before it leaves the screen: the
 * inspector's Escape binding outranks the tables, so it asks here first.
 */
internal object TableFilters {
    private val live = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<FilterableTableState<*>, Boolean>())

    internal fun register(state: FilterableTableState<*>) = synchronized(live) { live.add(state) }

    internal fun unregister(state: FilterableTableState<*>) = synchronized(live) { live.remove(state) }

    /** Clears every non-empty filter on screen; returns false (and changes nothing) when none had text. */
    fun clearIfAny(): Boolean {
        val typed = synchronized(live) { live.filter { it.filterText.isNotEmpty() } }
        typed.forEach { it.clearFilter() }
        return typed.isNotEmpty()
    }
}

/** A table state whose filter Escape can clear (see [TableFilters]). Use it for every screen table. */
@Composable
fun <T> rememberFilterTableState(): FilterableTableState<T> {
    val state = rememberTableState<T>()
    DisposableEffect(state) {
        TableFilters.register(state)
        onDispose { TableFilters.unregister(state) }
    }
    return state
}
