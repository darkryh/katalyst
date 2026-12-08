package io.github.darkryh.katalyst.config.yaml

import io.github.darkryh.katalyst.config.provider.ConfigBinder
import io.github.darkryh.katalyst.config.provider.ConfigPrefix
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class YamlTypedBindingTest {
    enum class Mode { FAST }

    @ConfigPrefix("sample")
    data class Settings(
        val yamlLabels: List<String>,
        val commaLabels: List<String>,
        val shortTimeout: Duration,
        val isoTimeout: Duration,
        val mode: Mode,
        val optional: String?,
        val fallback: Int = 7,
        val banner: String = "default banner",
        val substitutedBanner: String = "default banner",
        val emptyEnvBanner: String = "default banner",
    )

    @Test
    fun `binds YAML and substituted values to typed constructor parameters`() {
        val source = YamlConfigurationSource(
            YamlProfileLoader(
                baseConfigFile = "application-typed-binding.yaml",
                environmentReader = { null },
                propertyReader = { null },
            ),
            EnvironmentVariableSubstitutor(envProvider = { if (it == "KATALYST_EMPTY_BANNER") "" else null }),
        )
        val labels = listOf("first", "second")
        assertEquals(
            Settings(labels, labels, 30.seconds, 30.seconds, Mode.FAST, null, banner = ""),
            ConfigBinder.bind(Settings::class, source),
        )
    }
}
