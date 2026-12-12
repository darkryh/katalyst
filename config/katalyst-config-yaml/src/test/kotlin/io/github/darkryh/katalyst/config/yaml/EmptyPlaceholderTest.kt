package io.github.darkryh.katalyst.config.yaml

import io.github.darkryh.katalyst.config.provider.ConfigAot
import io.github.darkryh.katalyst.config.provider.ConfigBinder
import io.github.darkryh.katalyst.config.provider.ConfigPrefix
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * For the application's configuration a placeholder that resolves to an empty string (`${X:}`, `$X:`) means
 * unset: the key is absent and Kotlin defaults apply. A literal empty string is still a value.
 */
class EmptyPlaceholderTest {
    @ConfigPrefix("sample")
    data class Settings(
        val retries: Int = 3,
        val timeout: Duration = 30.seconds,
        val label: String = "default label",
        val note: String?,
        val styleDefault: String = "default style",
        val literal: String = "default literal",
    )

    private fun source() = YamlConfigurationSource(
        YamlProfileLoader(baseConfigFile = "application-empty-placeholder.yaml", environmentReader = { null }, propertyReader = { null }),
        EnvironmentVariableSubstitutor(envProvider = { null }),
    )

    // Pins that an empty placeholder is absent for getString/hasKey, so callers fall back to their default.
    @Test
    fun `an empty placeholder is an absent key for the provider`() {
        val provider = source()

        for (key in listOf("sample.retries", "sample.label", "sample.ktor-style")) {
            assertFalse(provider.hasKey(key), key)
            assertEquals("fallback", provider.getString(key, "fallback"), key)
        }
        assertEquals(true, provider.hasKey("sample.literal"))
        assertEquals("", provider.getString("sample.literal", "fallback"))
    }

    // Pins that the reflective binder applies the Kotlin defaults of Int, Duration, String and String? fields.
    @Test
    fun `the reflective binder uses the Kotlin defaults for empty placeholders`() {
        val bound = ConfigBinder.bind(Settings::class, source()) as Settings

        assertEquals(3, bound.retries)
        assertEquals(30.seconds, bound.timeout)
        assertEquals("default label", bound.label)
        assertNull(bound.note)
        assertEquals("default style", bound.styleDefault)
        assertEquals("", bound.literal)
    }

    // Pins that the calls generated binders make see the key as absent: optional parameters are skipped, nullable ones are null.
    @Test
    fun `the generated binder path skips optional parameters and returns null for nullable ones`() {
        val provider = source()

        assertEquals(ConfigAot.SKIPPED, ConfigAot.read(provider, "sample.retries", "Settings", "retries", optional = true, nullable = false))
        assertEquals(ConfigAot.SKIPPED, ConfigAot.read(provider, "sample.timeout", "Settings", "timeout", optional = true, nullable = false))
        assertEquals(ConfigAot.SKIPPED, ConfigAot.read(provider, "sample.label", "Settings", "label", optional = true, nullable = false))
        assertNull(ConfigAot.read(provider, "sample.note", "Settings", "note", optional = false, nullable = true))
    }
}
