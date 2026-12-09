package io.github.darkryh.katalyst.tui.ui

import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composition
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import com.github.ajalt.mordant.input.KeyboardEvent
import com.github.ajalt.mordant.input.MouseEvent
import com.github.ajalt.mordant.rendering.AnsiLevel
import com.github.ajalt.mordant.terminal.Terminal
import io.github.darkryh.dispatch.constraints.Constraints
import io.github.darkryh.dispatch.layout.LayoutNode
import io.github.darkryh.dispatch.navigation.LocalNavigator
import io.github.darkryh.dispatch.navigation.NavKey
import io.github.darkryh.dispatch.navigation.Navigator
import io.github.darkryh.dispatch.runtime.DispatchConfig
import io.github.darkryh.dispatch.runtime.DispatchNodeApplier
import io.github.darkryh.dispatch.runtime.DispatchScope
import io.github.darkryh.dispatch.runtime.FocusRegistry
import io.github.darkryh.dispatch.runtime.KeyboardInterceptor
import io.github.darkryh.dispatch.runtime.LocalDispatchScope
import io.github.darkryh.dispatch.runtime.LocalFocusRegistry
import io.github.darkryh.dispatch.runtime.LocalKeyboardInterceptor
import io.github.darkryh.dispatch.runtime.LocalTerminal
import io.github.darkryh.dispatch.runtime.LocalTerminalHeight
import io.github.darkryh.dispatch.runtime.LocalTerminalWidth
import io.github.darkryh.dispatch.runtime.LocalTheme
import io.github.darkryh.dispatch.theme.DispatchTheme
import io.github.darkryh.katalyst.tui.input.KeyRoutingHarness
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** One rendered frame: the raw lines (with colour codes) and what the user reads. */
class Rendered(val lines: List<String>) {
    /** The lines as a terminal shows them: escape sequences removed, trailing blanks trimmed. */
    val text: List<String> = lines.map { it.replace(ESCAPE, "").trimEnd() }

    /** Visible width of each line in terminal cells (escape sequences excluded, trailing blanks kept). */
    val widths: List<Int> = lines.map { cells(it.replace(ESCAPE, "").trimEnd()) }

    /** The full frame as one string, for readable assertion messages. */
    override fun toString(): String = text.joinToString("\n")

    fun contains(fragment: String): Boolean = text.any { fragment in it }

    companion object {
        val ESCAPE = Regex("\u001B\\[[0-?]*[ -/]*[@-~]|\u001B\\][^\u0007]*\u0007")

        /** Cell width of plain text: wide (East Asian W/F) code points count as two. */
        fun cells(text: String): Int = text.codePoints().map { cp -> if (isWide(cp)) 2 else 1 }.sum()

        private fun isWide(cp: Int): Boolean =
            cp in 0x1100..0x115F || cp in 0x2E80..0xA4CF || cp in 0xAC00..0xD7A3 || cp in 0xF900..0xFAFF ||
                cp in 0xFE30..0xFE4F || cp in 0xFF00..0xFF60 || cp in 0xFFE0..0xFFE6 ||
                cp in 0x1F300..0x1F64F || cp in 0x1F900..0x1F9FF || cp in 0x231A..0x231B || cp in 0x23E9..0x23EC ||
                cp == 0x23F0 || cp == 0x23F3 || cp in 0x25FD..0x25FE || cp in 0x2614..0x2615
    }
}

/**
 * A live inspector composition without a terminal: the same Dispatch applier, composition locals
 * and keyboard interceptor the app uses, a [width] x [height] colour terminal, and a real
 * recomposer driven frame by frame, so key presses change state and the next [frame] shows it.
 */
class UiSession(
    val width: Int,
    val height: Int = 42,
    theme: DispatchTheme = DispatchTheme.Dark,
    content: @Composable () -> Unit,
) : AutoCloseable {
    private val terminal = Terminal(ansiLevel = AnsiLevel.TRUECOLOR, width = width, height = height, interactive = false)
    val interceptor = KeyboardInterceptor()

    /** Every route the content asked to open, in order. */
    val navigated = mutableListOf<NavKey>()
    private val navigator = object : Navigator {
        override fun <T : NavKey> navigate(key: T) { navigated += key }
        override fun popBackStack(): Boolean = true
    }
    private val clock = BroadcastFrameClock()
    private val scope = CoroutineScope(Dispatchers.Unconfined + clock)
    private val recomposer = Recomposer(scope.coroutineContext)
    private val root = LayoutNode("root")
    private val composition = Composition(DispatchNodeApplier(root), recomposer)
    private val dispatchScope = TestDispatchScope(terminal, theme, width, height)

    init {
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        composition.setContent {
            CompositionLocalProvider(
                LocalTerminal provides terminal,
                LocalTerminalWidth provides width,
                LocalTerminalHeight provides height,
                LocalTheme provides theme,
                LocalDispatchScope provides dispatchScope,
                LocalKeyboardInterceptor provides interceptor,
                LocalFocusRegistry provides FocusRegistry(),
                LocalNavigator provides navigator,
            ) { content() }
        }
        settle()
    }

    /** Applies pending state changes and runs the recompositions they cause. */
    fun settle() {
        repeat(3) {
            Snapshot.sendApplyNotifications()
            clock.sendFrame(System.nanoTime())
        }
    }

    /** Presses [key] (W3C name: `"Escape"`, `"ArrowDown"`, or one character) and settles. */
    fun press(key: String): Boolean = interceptor.tryIntercept(KeyRoutingHarness.event(key)).also { settle() }

    /** Types each character of [text]. */
    fun type(text: String) = text.forEach { press(it.toString()) }

    fun frame(): Rendered {
        settle()
        return Rendered(root.children.flatMap { it.measure(Constraints.fixedWidth(width)).lines })
    }

    override fun close() {
        composition.dispose()
        recomposer.cancel()
        scope.cancel()
    }
}

/** Renders [content] once and returns the frame. */
fun render(width: Int, height: Int = 42, content: @Composable () -> Unit): Rendered =
    UiSession(width, height, content = content).use { it.frame() }

private class TestDispatchScope(
    override val terminal: Terminal,
    override val theme: DispatchTheme,
    override val terminalWidth: Int,
    override val terminalHeight: Int,
) : DispatchScope {
    override val args: Array<String> = emptyArray()
    override fun config(block: DispatchConfig.() -> Unit) = Unit
    override fun exit(code: Int) = Unit
    override fun hasFlag(name: String) = false
    override fun getArgument(name: String): String? = null
    override fun launch(block: suspend CoroutineScope.() -> Unit): Job = Job()
    override fun clearScreen(clearScrollback: Boolean) = Unit
    override fun onKeyEvent(handler: (KeyboardEvent) -> Unit) = Unit
    override fun onMouseEvent(handler: (MouseEvent) -> Unit) = Unit
    override fun content(block: @Composable () -> Unit) = Unit
}
