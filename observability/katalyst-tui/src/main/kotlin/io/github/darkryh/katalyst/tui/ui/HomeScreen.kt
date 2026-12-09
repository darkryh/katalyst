package io.github.darkryh.katalyst.tui.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.darkryh.dispatch.input.Key
import io.github.darkryh.dispatch.layout.Alignment
import io.github.darkryh.dispatch.layout.Arrangement
import io.github.darkryh.dispatch.layout.Box
import io.github.darkryh.dispatch.layout.Column
import io.github.darkryh.dispatch.layout.Row
import io.github.darkryh.dispatch.modifier.BorderStyle
import io.github.darkryh.dispatch.modifier.Modifier
import io.github.darkryh.dispatch.modifier.fillMaxWidth
import io.github.darkryh.dispatch.modifier.height
import io.github.darkryh.dispatch.modifier.width
import io.github.darkryh.dispatch.navigation.LocalNavigator
import io.github.darkryh.dispatch.runtime.KeyBindings
import io.github.darkryh.dispatch.runtime.LocalTheme
import io.github.darkryh.dispatch.runtime.requireDispatchScope
import io.github.darkryh.dispatch.theme.DispatchTheme
import io.github.darkryh.dispatch.widget.Panel
import io.github.darkryh.dispatch.widget.Text
import io.github.darkryh.katalyst.telemetry.model.TelemetrySnapshot

/** Every tile is exactly this size — the grid owes its calm to the uniformity. */
internal const val TILE_WIDTH = 40
private const val FULL_TILE_HEIGHT = 5
/** Cells inside a tile's border (the panel adds no padding). */
internal const val TILE_INNER = TILE_WIDTH - 2
private const val TILE_GAP = 2

/**
 * The dashboard: one live tile per [Section], two per row. Each tile is
 *
 * ```
 * ╭──────────────────────────────────────╮
 * │1  ⇄ HTTP                            ✓│   number key · glyph · name · status
 * │12 requests · 4xx 6 · p95 32 ms       │   live summary, coloured by its tone
 * │Routes, request rates and latency     │   what you will find inside
 * ╰──────────────────────────────────────╯
 * ```
 *
 * Two columns at every width that fits them (one below that), so the arrow keys always move the
 * same way; digits 1–0 jump straight to a section (bound globally in Main). Arrows move, Enter
 * opens — unless the command palette owns the keyboard.
 */
@Composable
fun HomeScreen(snapshot: TelemetrySnapshot?) {
    val theme = LocalTheme.current
    val navigator = LocalNavigator.current
    val scope = requireDispatchScope()
    var selected by HomeSelection::index
    val sections = Section.entries

    val columns = if (scope.terminalWidth >= TILE_WIDTH * 2 + TILE_GAP) 2 else 1

    // HARD frame budget: Dispatch renders inline with absolute cursor rows — a frame taller than
    // the terminal paints corrupted (rows go missing). Fixed rows around the grid: banner +
    // chrome(2) + dividers(2) + prompt(1) + hints(1) + command list when open(3). The grid
    // degrades to fit: first the row gap goes, then tiles shrink 5 → 4 (no description) → 3
    // (title and status only).
    val gridRows = (sections.size + columns - 1) / columns
    val budget = scope.terminalHeight - bannerRows(scope.terminalHeight) - 9
    val rowGap = if (gridRows * FULL_TILE_HEIGHT + (gridRows - 1) <= budget) 1 else 0
    val tileHeight = listOf(FULL_TILE_HEIGHT, 4, 3)
        .firstOrNull { gridRows * it + (gridRows - 1) * rowGap <= budget }
        ?: 3

    // KeyBindings consume their keys even when the handler no-ops, so while the palette owns the
    // keyboard these must be UNREGISTERED (conditional composition), not merely guarded — a
    // guarded Enter binding would still swallow the palette's submit.
    if (!PaletteState.active) {
        KeyBindings {
            on(Key.ArrowRight, "next") { selected = (selected + 1).coerceIn(0, sections.lastIndex) }
            on(Key.ArrowLeft, "prev") { selected = (selected - 1).coerceIn(0, sections.lastIndex) }
            on(Key.ArrowDown, "down") { selected = (selected + columns).coerceAtMost(sections.lastIndex) }
            on(Key.ArrowUp, "up") { if (selected - columns >= 0) selected -= columns }
            on(Key.Enter, "open") { navigator.navigate(sections[selected].route) }
        }
    }

    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(rowGap)) {
        sections.chunked(columns).forEachIndexed { rowIndex, rowSections ->
            Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
                Row(horizontalArrangement = Arrangement.spacedBy(TILE_GAP)) {
                    rowSections.forEachIndexed { columnIndex, section ->
                        val index = rowIndex * columns + columnIndex
                        Tile(section, sectionSummary(section, snapshot), selected == index, tileHeight, theme)
                    }
                }
            }
        }
    }
}

@Composable
internal fun Tile(section: Section, summary: SectionSummary, isSelected: Boolean, tileHeight: Int, theme: DispatchTheme) {
    Panel(
        borderStyle = if (isSelected) BorderStyle.Double else BorderStyle.Rounded,
        modifier = Modifier.width(TILE_WIDTH).height(tileHeight),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(0)) {
            // One line: an unconstrained Row inside a Panel claims the whole height.
            Row(modifier = Modifier.height(1)) {
                Text(tileTitle(section), style = if (isSelected) theme.accent else theme.primary)
                Text(summary.tone.glyph.ifEmpty { " " }, style = theme.toneStyle(summary.tone))
            }
            if (tileHeight >= 4) {
                Text(fitTo(summary.text, TILE_INNER), style = theme.toneStyle(summary.tone))
            }
            if (tileHeight >= FULL_TILE_HEIGHT) {
                Text(fitTo(section.description, TILE_INNER), style = theme.muted)
            }
        }
    }
}

/**
 * `1  ⇄ HTTP` padded so the status glyph that follows lands in the tile's last cell. Section glyphs
 * are single-width by contract (see [Section]).
 */
internal fun tileTitle(section: Section): String {
    val lead = "${section.key}  "
    val name = " ${section.title}"
    val used = lead.length + ICON_CELLS + name.length
    return lead + section.icon + name + " ".repeat((TILE_INNER - 1 - used).coerceAtLeast(1))
}

private const val ICON_CELLS = 1

/** [text] cut to [width] cells with a trailing `…`, or padded to exactly [width]. */
internal fun fitTo(text: String, width: Int): String =
    if (text.length <= width) text.padEnd(width) else text.take(width - 1) + "…"

/**
 * The dashboard's selected tile, hoisted OUT of composition: `remember` state dies when Home
 * leaves composition on push, and popping back must land on the tile the user left from.
 * Process-wide is correct here — one terminal, one dashboard.
 */
internal object HomeSelection {
    var index by mutableStateOf(0)
}
