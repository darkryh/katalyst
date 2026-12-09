package io.github.darkryh.katalyst.tui.ui

import kotlin.test.Test
import kotlin.test.assertEquals

/** The casing and colour rules every screen relies on. */
class StyleTest {
    @Test
    fun `labels and chips read as sentences`() {
        assertEquals("Boot complete", sentenceCase("boot complete"))
        assertEquals("Health OK", sentenceCase("health OK"))
        assertEquals("⚠ Rolled back 1", sentenceCase("⚠ rolled back 1"))
        assertEquals("✗ No keepalive", sentenceCase("✗ no keepalive"))
        assertEquals("Already Capitalised", sentenceCase("Already Capitalised"))
    }

    @Test
    fun `numbers, units and identifiers are left as written`() {
        assertEquals("5xx 0", sentenceCase("5xx 0"))
        assertEquals("2 warnings", sentenceCase("2 warnings"))
        assertEquals("app.debug", sentenceCase("app.debug"))
        assertEquals("/health", sentenceCase("/health"))
        assertEquals("authentication.broadcast", sentenceCase("authentication.broadcast"))
        assertEquals("1_normalize_auth_account_status", sentenceCase("1_normalize_auth_account_status"))
        assertEquals("", sentenceCase(""))
    }

    @Test
    fun `a stat's leading glyph decides its colour`() {
        assertEquals(Tone.BAD, chipOf("✗ failed 1").tone)
        assertEquals(Tone.WARN, chipOf("⚠ rolled back 1").tone)
        assertEquals(Tone.OK, chipOf("✓ plugin").tone)
        assertEquals(Tone.NEUTRAL, chipOf("requests 11").tone)
    }

    @Test
    fun `a chip shows its tone glyph once, then sentence-cased text`() {
        assertEquals("✓ Container ready", StatusChip("container ready", Tone.OK).label)
        assertEquals("⚠ Rolled back 1", chipOf("⚠ rolled back 1").label)
        assertEquals("DI Koin", StatusChip("DI Koin").label)
        assertEquals("● Booting…", StatusChip("Booting…", Tone.INFO).label)
    }

    @Test
    fun `every tone has distinct chip colours`() {
        val fills = Tone.entries.map { chipColors(it).first.toString() }
        assertEquals(fills.size, fills.toSet().size)
    }
}
