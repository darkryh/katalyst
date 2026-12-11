package io.github.darkryh.katalyst.telemetry.capture

import io.github.darkryh.katalyst.config.provider.requiredString
import io.github.darkryh.katalyst.config.yaml.YamlConfigurationSource
import io.github.darkryh.katalyst.config.yaml.YamlProfileLoader
import io.github.darkryh.katalyst.core.config.ConfigException
import io.github.darkryh.katalyst.telemetry.model.EnvOutcome
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConfigCapturerTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `merged profile and empty substitutions retain value-free provenance`() {
        val provider = inventoryConfiguration()
        assertFalse(provider.hasKey("app.credential"))
        assertEquals("profile-widget", provider.requiredString("widget.label"))
        assertFailsWith<ConfigException> { provider.requiredString("app.credential") }

        val snapshot = ConfigCapturer().snapshot(provider)
        assertEquals("telemetry-test", snapshot.activeProfile)
        assertEquals("env:KATALYST_PROFILE", snapshot.profileSource)
        assertEquals(mapOf("telemetry-test.yaml" to true, "application-telemetry-test.yaml" to true), snapshot.filesLoaded)
        val entries = snapshot.entries.associateBy { it.key }
        assertEquals("application-telemetry-test.yaml", entries.getValue("widget.label").provenance)
        assertEquals("telemetry-test.yaml", entries.getValue("app.credential").provenance)
        assertTrue(entries.getValue("app.credential").unset)
        assertEquals("(unset)", entries.getValue("app.credential").maskedValue)
        assertEquals("test-owner", entries.getValue("app.owner").maskedValue)
        assertEquals(entries.size, snapshot.totalKeys)
        assertEquals(
            mapOf("TEST_MODE" to EnvOutcome.USED_DEFAULT, "TEST_OWNER" to EnvOutcome.FROM_ENV, "TEST_CREDENTIAL" to EnvOutcome.USED_EMPTY),
            snapshot.envLedger.associate { it.variable to it.outcome },
        )
        assertTrue(snapshot.envLedger.all { it.maskedValue == null })
        assertEquals(listOf("TEST_CREDENTIAL"), snapshot.unresolvedEnvVars)
        assertEquals(mapOf("widget.label" to true, "app.credential" to false), snapshot.requiredKeys.associate { it.key to it.present })
    }

    @Test
    fun `external file provenance is retained while the value is masked`() {
        val file = Files.writeString(directory.resolve("application.yaml"), "app:\n  credential: local-only")
        val provider = YamlConfigurationSource(YamlProfileLoader(
            baseConfigFile = "application.yaml",
            environmentReader = { null },
            propertyReader = { name -> directory.toString().takeIf { name == "katalyst.config.dir" } },
        ))

        val snapshot = ConfigCapturer().snapshot(provider)
        val credential = snapshot.entries.single { it.key == "app.credential" }
        assertEquals(true, snapshot.filesLoaded["file:$file"])
        assertEquals("file:$file", credential.provenance)
        assertEquals("****", credential.maskedValue)
    }
}
