package io.github.darkryh.katalyst.tui.ui

import androidx.compose.runtime.Composable
import io.github.darkryh.dispatch.layout.Arrangement
import io.github.darkryh.dispatch.layout.Column
import io.github.darkryh.dispatch.layout.Row
import io.github.darkryh.dispatch.modifier.Modifier
import io.github.darkryh.dispatch.modifier.fillMaxWidth
import io.github.darkryh.dispatch.modifier.weight
import io.github.darkryh.dispatch.theme.DispatchTheme
import io.github.darkryh.dispatch.widget.Text
import io.github.darkryh.katalyst.telemetry.model.HealthLevel
import io.github.darkryh.katalyst.tui.viewmodel.AttachStatus
import io.github.darkryh.katalyst.tui.viewmodel.InspectorUiState

/**
 * Top chrome shown above every screen (below the banner):
 *
 * ```
 * Katalyst Inspector   Attached  katalyst-example  pid 1234                                    ●
 *  ✓ Container ready   DI Koin   ✓ Boot complete   ✓ Health OK   http://localhost:8080
 * ```
 *
 * The first line says who you are looking at, coloured by attach state, with the health dot at the
 * right edge; the second is the badge strip, each badge coloured and marked by its [Tone]. Both are
 * pure functions of the state ([attachLine], [headerChips]) so their wording and colours are tested.
 */
@Composable
fun Chrome(state: InspectorUiState, theme: DispatchTheme) {
    val attach = attachLine(state)
    val health = state.snapshot?.health
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(0)) {
        Row(modifier = Modifier.fillMaxWidth()) {
            Text("Katalyst Inspector", style = theme.primary)
            Text("   ", style = theme.muted)
            Text(attach.text, style = theme.toneStyle(attach.tone), modifier = Modifier.weight(1f), maxLines = 1)
            Text(healthGlyph(health?.level), style = theme.toneStyle(healthTone(health?.level)))
        }
        StatusChips(headerChips(state))
    }
}

private fun healthGlyph(level: HealthLevel?): String = when (level) {
    HealthLevel.OK -> "●"
    HealthLevel.DEGRADED -> "◐"
    HealthLevel.ERROR -> "○"
    null -> "·"
}

private fun healthTone(level: HealthLevel?): Tone = when (level) {
    HealthLevel.OK -> Tone.OK
    HealthLevel.DEGRADED -> Tone.WARN
    HealthLevel.ERROR -> Tone.BAD
    null -> Tone.NEUTRAL
}

/** The attach part of the title line and its colour. */
data class AttachLine(val text: String, val tone: Tone)

fun attachLine(state: InspectorUiState): AttachLine = when (val attach = state.attach) {
    AttachStatus.Discovering -> AttachLine("Discovering…", Tone.WARN)
    is AttachStatus.Attached -> {
        val app = displayAppName(state.snapshot?.meta?.appName ?: attach.descriptor.appName)
        AttachLine("Attached  $app  pid ${attach.descriptor.pid}", Tone.OK)
    }
    AttachStatus.Detached -> AttachLine(sentenceCase(state.lastError ?: "Detached — no backend"), Tone.BAD)
}

/**
 * The badge strip under the title, in reading order: container, DI engine, boot, health, the
 * warning tally only when there is one, and where the application serves.
 */
fun headerChips(state: InspectorUiState): List<StatusChip> {
    val health = state.snapshot?.health ?: return listOf(StatusChip("Waiting for the first snapshot…", Tone.NEUTRAL))
    return buildList {
        add(if (health.containerReady) StatusChip("Container ready", Tone.OK) else StatusChip("Container not ready", Tone.BAD))
        health.activeEngineId?.let { add(StatusChip("DI ${it.replaceFirstChar(Char::uppercaseChar)}")) }
        add(
            when {
                health.bootComplete -> StatusChip("Boot complete", Tone.OK)
                health.bootFailedPhase != null -> StatusChip("Boot failed: ${health.bootFailedPhase}", Tone.BAD)
                else -> StatusChip("Booting…", Tone.INFO)
            },
        )
        add(
            when (health.level) {
                HealthLevel.OK -> StatusChip("Health OK", Tone.OK)
                HealthLevel.DEGRADED -> StatusChip("Health degraded", Tone.WARN)
                HealthLevel.ERROR -> StatusChip("Health error", Tone.BAD)
            },
        )
        if (health.criticalCount > 0) add(StatusChip(plural(health.criticalCount, "critical issue"), Tone.BAD))
        if (health.warningCount > 0) add(StatusChip(plural(health.warningCount, "warning"), Tone.WARN))
        serverUrl(state)?.let { add(StatusChip(it)) }
    }
}

/**
 * Where the application serves HTTP, as a user would type it: a wildcard bind (`0.0.0.0`, `::`)
 * becomes `localhost`. Null until the HTTP section reports a port. (The telemetry port, which
 * changes every run, is deliberately not shown: it is plumbing, not the app.)
 */
fun serverUrl(state: InspectorUiState): String? {
    val http = state.snapshot?.http ?: return null
    if (http.port <= 0) return null
    val host = when (val raw = http.host?.trim().orEmpty()) {
        "", "0.0.0.0", "::", "[::]", "0:0:0:0:0:0:0:0" -> "localhost"
        else -> raw
    }
    return "http://$host:${http.port}"
}

/**
 * A readable application name. Older backends report the main class's file facade
 * (`ApplicationKt`); that is a compiler artefact, so it is shown without the `Kt` suffix.
 */
fun displayAppName(raw: String): String =
    if (raw.length > 2 && raw.endsWith("Kt") && raw.none { it == '-' || it == '.' || it == ' ' }) raw.dropLast(2) else raw
