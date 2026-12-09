package io.github.darkryh.katalyst.tui.ui.screens

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composition
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import com.github.ajalt.mordant.rendering.AnsiLevel
import com.github.ajalt.mordant.terminal.Terminal
import io.github.darkryh.dispatch.constraints.Constraints
import io.github.darkryh.dispatch.layout.LayoutNode
import io.github.darkryh.dispatch.runtime.DispatchNodeApplier
import io.github.darkryh.dispatch.runtime.LocalTerminal
import io.github.darkryh.dispatch.runtime.LocalTerminalHeight
import io.github.darkryh.dispatch.runtime.LocalTerminalWidth
import io.github.darkryh.dispatch.theme.DispatchTheme
import io.github.darkryh.katalyst.telemetry.model.BootPhase
import io.github.darkryh.katalyst.telemetry.model.PhaseStatus
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Renders the Boot screen's phase row through Dispatch, in colour, the way the inspector draws it.
 *
 * Phase messages are often longer than the space left after the name and duration, so the row cuts
 * them with an ellipsis. Dispatch used to cut the last three raw characters of the coloured line,
 * which are its closing reset: the terminal showed `0m` after the message and the row came out
 * three cells too wide, wrapping into a blank line under it.
 */
class BootPhaseRowRenderTest {
    private val escape = Regex("\u001B\\[[0-?]*[ -/]*[@-~]")

    private fun render(width: Int, content: @Composable () -> Unit): List<String> {
        val terminal = Terminal(ansiLevel = AnsiLevel.TRUECOLOR, width = width, height = 40, interactive = false)
        val root = LayoutNode("root")
        val recomposer = Recomposer(EmptyCoroutineContext)
        val composition = Composition(DispatchNodeApplier(root), recomposer)
        try {
            composition.setContent {
                CompositionLocalProvider(
                    LocalTerminal provides terminal,
                    LocalTerminalWidth provides width,
                    LocalTerminalHeight provides 40,
                ) { content() }
            }
            // The root only holds the composed nodes; the row is its single child.
            return root.children.single().measure(Constraints.fixedWidth(width)).lines
        } finally {
            composition.dispose()
            recomposer.cancel()
        }
    }

    private fun phase(message: String) = BootPhase(
        ref = "discovery",
        name = "Component Discovery & Registration",
        status = PhaseStatus.COMPLETED,
        durationMs = 56,
        message = message,
    )

    @Test
    fun `a long phase message is cut with an ellipsis and no broken escape code`() {
        val message = "Discovered repositories, services, components, and validators with dependency validation"

        val lines = render(92) { BootPhaseRow(phase(message), DispatchTheme.Dark) }.filter { it.isNotBlank() }

        assertEquals(1, lines.size, "the row stays on one line, no wrapped blank row: $lines")
        val shown = lines.single().replace(escape, "").trimEnd()
        assertTrue(shown.startsWith("✓ Component Discovery & Registration"), shown)
        assertTrue(shown.endsWith("..."), "the message ends with an ellipsis: <$shown>")
        assertFalse("0m" in shown, "no fragment of a reset code on screen: <$shown>")
        assertFalse('\u001B' in shown || '[' in shown, "no half escape sequence on screen: <$shown>")
        assertTrue(shown.length <= 92, "fits the terminal (${shown.length} > 92): <$shown>")
    }

    @Test
    fun `a phase message that fits is shown whole`() {
        val lines = render(92) { BootPhaseRow(phase("Registered 2 transaction adapter(s)"), DispatchTheme.Dark) }
            .filter { it.isNotBlank() }

        assertEquals(1, lines.size)
        val shown = lines.single().replace(escape, "").trimEnd()
        assertTrue(shown.endsWith("Registered 2 transaction adapter(s)"), shown)
    }
}
