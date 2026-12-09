package io.github.darkryh.katalyst.telemetry.model

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class SnapshotCompatibilityTest {
    @Test
    fun `v1 snapshots without the unset or drift flags still decode`() {
        val snapshot = Json.decodeFromString<TelemetrySnapshot>(
            """
            {
              "schemaVersion": 1,
              "capturedAtEpochMs": 100,
              "meta": {
                "appName": "example",
                "pid": 7,
                "katalystVersion": "1",
                "startedAtEpochMs": 90,
                "telemetryHost": "127.0.0.1",
                "telemetryPort": 12345
              },
              "health": {"level": "OK", "containerReady": true, "bootComplete": true},
              "migrations": {"schemaDriftStatements": 0},
              "config": {"entries": [{"key": "optional.endpoint", "maskedValue": ""}]}
            }
            """.trimIndent(),
        )

        assertEquals(TELEMETRY_SCHEMA_VERSION, snapshot.schemaVersion)
        assertFalse(checkNotNull(snapshot.config).entries.single().unset)
        assertFalse(checkNotNull(snapshot.migrations).schemaDriftChecked)
    }
}
