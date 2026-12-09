package io.github.darkryh.katalyst.tui.ui

import io.github.darkryh.dispatch.theme.DispatchTheme
import java.lang.Character.UnicodeBlock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The dashboard tiles: content, alignment at every height, and the glyph contract. */
class HomeTileRenderTest {
    private fun tile(section: Section, summary: SectionSummary, height: Int = 5, selected: Boolean = false) =
        render(width = TILE_WIDTH) { Tile(section, summary, isSelected = selected, tileHeight = height, theme = DispatchTheme.Dark) }

    @Test
    fun `a full tile shows title, live summary and description inside its border`() {
        val frame = tile(Section.HTTP, SectionSummary("12 requests · 4xx 6 · p95 32 ms", Tone.OK))

        assertEquals(5, frame.text.size, frame.toString())
        assertTrue(frame.text[1].startsWith("│3  ⇄ HTTP"), frame.toString())
        assertTrue(frame.text[2].startsWith("│12 requests · 4xx 6 · p95 32 ms"), frame.toString())
        assertTrue(frame.text[3].startsWith("│${Section.HTTP.description}"), frame.toString())
    }

    @Test
    fun `every tile is exactly its width, with the status glyph in the last inner cell`() {
        Section.entries.forEach { section ->
            listOf(Tone.OK, Tone.WARN, Tone.BAD).forEach { tone ->
                val frame = tile(section, SectionSummary("a summary that is far too long to fit inside one tile row", tone))
                frame.widths.forEachIndexed { row, width -> assertEquals(TILE_WIDTH, width, "$section row $row:\n$frame") }
                assertTrue(frame.text[1].endsWith("${tone.glyph}│"), "$section:\n$frame")
                assertTrue(frame.text[2].endsWith("…│"), "long summaries are cut with an ellipsis:\n$frame")
            }
        }
    }

    @Test
    fun `short terminals drop the description, then the summary`() {
        val summary = SectionSummary("Pool 0 busy of 2 (max 10)", Tone.OK)
        val four = tile(Section.PERSISTENCE, summary, height = 4)
        assertEquals(4, four.text.size); assertTrue(four.contains("Pool 0 busy")); assertTrue(!four.contains("Connection pool and"))
        val three = tile(Section.PERSISTENCE, summary, height = 3)
        assertEquals(3, three.text.size); assertTrue(three.contains("≣ Persistence")); assertTrue(!three.contains("Pool 0 busy"))
    }

    @Test
    fun `the summary line is coloured by its tone`() {
        val warn = tile(Section.EVENTS, SectionSummary("1 event with no handler", Tone.WARN))
        val ok = tile(Section.EVENTS, SectionSummary("1 event with no handler", Tone.OK))
        assertTrue(warn.lines[2] != ok.lines[2], "same text, different tone, must not render identically")
    }

    @Test
    fun `section glyphs are single-cell symbols that need no special font`() {
        Section.entries.forEach { section ->
            val icon = section.icon
            assertEquals(1, icon.codePointCount(0, icon.length), "$section: one code point")
            val cp = icon.codePointAt(0)
            assertTrue(cp < 0x1F000, "$section: not an emoji-plane symbol")
            assertTrue(UnicodeBlock.of(cp) != UnicodeBlock.PRIVATE_USE_AREA, "$section: no Nerd Font private-use glyph")
            assertEquals(1, Rendered.cells(icon), "$section: one terminal cell")
        }
        assertEquals(Section.entries.size, Section.entries.map { it.icon }.toSet().size, "glyphs are distinct")
        assertEquals("1234567890", Section.entries.joinToString("") { it.key.toString() })
    }

    @Test
    fun `tile descriptions fit without being cut`() {
        Section.entries.forEach { assertTrue(it.description.length <= TILE_INNER, "${it.title}: ${it.description.length} > $TILE_INNER") }
    }

    @Test
    fun `section lookup by key and palette command`() {
        assertEquals(Section.CONFIG, Section.forKey('0'))
        assertEquals(Section.HTTP, Section.forCommand("HTTP"))
        assertEquals(null, Section.forCommand("nope"))
    }
}
