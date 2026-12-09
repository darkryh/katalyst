package io.github.darkryh.katalyst.tui.ui

import io.github.darkryh.katalyst.telemetry.model.TelemetrySnapshot
import io.github.darkryh.katalyst.telemetry.model.DescriptorStatus
import io.github.darkryh.katalyst.telemetry.model.RunDescriptor
import io.github.darkryh.katalyst.tui.viewmodel.AttachStatus
import io.github.darkryh.katalyst.tui.viewmodel.InspectorUiState
import kotlinx.serialization.json.Json

/**
 * A real snapshot captured from `samples/katalyst-example` after traffic (requests with 2xx/4xx
 * results, a registration and login, a WebSocket session, one domain event, two cron jobs).
 */
internal val sampleSnapshot: TelemetrySnapshot by lazy {
    val raw = requireNotNull(Fixtures::class.java.getResource("/sample-snapshot.json")).readText()
    Json { ignoreUnknownKeys = true }.decodeFromString(TelemetrySnapshot.serializer(), raw)
}

internal fun descriptorFor(snapshot: TelemetrySnapshot, appName: String = snapshot.meta.appName) = RunDescriptor(
    appName = appName,
    pid = snapshot.meta.pid,
    katalystVersion = snapshot.meta.katalystVersion,
    host = snapshot.meta.telemetryHost,
    telemetryPort = snapshot.meta.telemetryPort,
    wsToken = "test-token",
    startedAtEpochMs = snapshot.meta.startedAtEpochMs,
    status = DescriptorStatus.READY,
)

internal fun attachedState(snapshot: TelemetrySnapshot = sampleSnapshot) = InspectorUiState(
    attach = AttachStatus.Attached(descriptorFor(snapshot)),
    snapshot = snapshot,
    selected = descriptorFor(snapshot),
)

private object Fixtures
