package io.github.darkryh.katalyst.tui.ui

import androidx.compose.runtime.Composable
import com.github.ajalt.mordant.rendering.TextColors.Companion.rgb
import com.github.ajalt.mordant.rendering.TextStyle
import io.github.darkryh.dispatch.layout.Row
import io.github.darkryh.dispatch.layout.Spacer
import io.github.darkryh.dispatch.modifier.Modifier
import io.github.darkryh.dispatch.modifier.width
import io.github.darkryh.dispatch.theme.DispatchTheme
import io.github.darkryh.dispatch.widget.Chip

/**
 * The inspector's visual language, in one place so every screen speaks it the same way.
 *
 * - Every status is a [Tone]: green when healthy, amber when it needs a look, red when broken,
 *   blue for neutral facts worth noticing, grey for plain facts. A tone is always paired with its
 *   [Tone.glyph], so the meaning survives a terminal without colour.
 * - Labels and chips read as sentences: the first letter is capitalised ([sentenceCase]);
 *   identifiers (keys, paths, class names) are never touched.
 */
enum class Tone(val glyph: String) {
    OK("✓"),
    WARN("⚠"),
    BAD("✗"),
    INFO("●"),
    NEUTRAL(""),
}

/** A header or stat chip: its words and how it should be read. */
data class StatusChip(val text: String, val tone: Tone = Tone.NEUTRAL) {
    /** What the chip prints: the tone's glyph (unless the text already starts with one), then the text. */
    val label: String
        get() {
            val body = sentenceCase(text)
            return if (tone.glyph.isEmpty() || body.startsWith(tone.glyph) || startsWithGlyph(body)) body
            else "${tone.glyph} $body"
        }
}

/**
 * A chip from a plain stat string, its tone read from a leading status glyph (`✗` bad, `⚠` warn,
 * `✓` ok). Lets screens keep building their stats as strings while still getting colour.
 */
fun chipOf(text: String): StatusChip = StatusChip(
    text,
    when {
        text.startsWith(Tone.BAD.glyph) -> Tone.BAD
        text.startsWith(Tone.WARN.glyph) -> Tone.WARN
        text.startsWith(Tone.OK.glyph) -> Tone.OK
        else -> Tone.NEUTRAL
    },
)

/** Foreground style for text carrying [tone]. */
fun DispatchTheme.toneStyle(tone: Tone): TextStyle = when (tone) {
    Tone.OK -> success
    Tone.WARN -> warning
    Tone.BAD -> error
    Tone.INFO -> info
    Tone.NEUTRAL -> primary
}

/** A row of tone-coloured chips. */
@Composable
fun StatusChips(chips: List<StatusChip>, gap: Int = 1) {
    if (chips.isEmpty()) return
    Row {
        chips.forEachIndexed { index, chip ->
            val (fill, text) = chipColors(chip.tone)
            Chip(text = chip.label, fill = fill, textStyle = text)
            if (index != chips.lastIndex && gap > 0) Spacer(Modifier.width(gap))
        }
    }
}

/** Background fill and text colour of a chip with [tone]: a dark tint of the tone, with a light text. */
internal fun chipColors(tone: Tone): Pair<TextStyle, TextStyle> = when (tone) {
    Tone.OK -> rgb("#1D3B2A") to rgb("#8BE3B0")
    Tone.WARN -> rgb("#3E3315") to rgb("#F4C95D")
    Tone.BAD -> rgb("#45201F") to rgb("#FF9A8F")
    Tone.INFO -> rgb("#1D2F47") to rgb("#9CCBFF")
    Tone.NEUTRAL -> rgb("#2E3138") to rgb("#E6EAF0")
}

/**
 * Capitalises the first letter of [text], skipping a leading status glyph: `"boot complete"` →
 * `"Boot complete"`, `"⚠ rolled back 1"` → `"⚠ Rolled back 1"`. Only the first letter changes, so
 * `"p95 42 ms"` becomes `"P95 42 ms"` and acronyms stay as written.
 */
fun sentenceCase(text: String): String {
    val start = text.indexOfFirst { it.isLetterOrDigit() }
    // A leading number keeps its unit as written: `5xx 0`, `2 warnings`.
    if (start < 0 || !text[start].isLowerCase()) return text
    // Leave identifiers alone: a word that is a path, key or class name (`/health`, `app.debug`).
    val word = text.substring(start).takeWhile { !it.isWhitespace() }
    if (start > 0 && text[start - 1] in "/.:_-") return text
    if (word.contains('.') || word.contains('/') || word.contains('_')) return text
    return text.substring(0, start) + text[start].uppercaseChar() + text.substring(start + 1)
}

private fun startsWithGlyph(text: String): Boolean =
    text.isNotEmpty() && Tone.entries.any { it.glyph.isNotEmpty() && text.startsWith(it.glyph) }

/** `1 warning`, `2 warnings`. */
internal fun plural(count: Number, one: String, many: String = one + "s"): String =
    "$count ${if (count.toLong() == 1L) one else many}"
