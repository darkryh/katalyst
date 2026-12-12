package io.github.darkryh.katalyst.config.yaml.spi

import io.github.darkryh.katalyst.config.spi.ConfigFormat
import io.github.darkryh.katalyst.config.spi.LaunchValue
import io.github.darkryh.katalyst.config.spi.ProfileAwareConfigLoader
import io.github.darkryh.katalyst.config.spi.applicationConfigOf
import io.github.darkryh.katalyst.config.yaml.EnvironmentVariableSubstitutor
import io.github.darkryh.katalyst.config.yaml.YamlProfileLoader
import io.github.darkryh.katalyst.core.config.ConfigSourceDiagnostics
import io.ktor.server.config.*
import io.ktor.server.config.yaml.*

class YamlApplicationConfigLoader : ProfileAwareConfigLoader {
    override fun supports(format: ConfigFormat): Boolean = format.id.equals("yaml", ignoreCase = true)

    override fun load(paths: List<String>): ApplicationConfig {
        require(paths.isNotEmpty()) { "No config paths provided" }
        val configs: List<ApplicationConfig> = paths.map { path ->
            requireNotNull(YamlConfig(path)) { "Could not load YAML config at $path" }
        }
        if (configs.size == 1) return configs.first()

        // Last wins. The documents are merged as trees before they are flattened, so a list in a later
        // file replaces the whole list of an earlier one instead of leaving its extra elements behind.
        return applicationConfigOf(configs.map { it.toMap() }.reduce(::mergeTrees))
    }

    override fun resolveProfiledPaths(baseName: String): List<String> = YamlProfileLoader().profiledFileNames(baseName)

    /**
     * Merges the packaged and external YAML layers once, with the same profile selection as
     * [io.github.darkryh.katalyst.config.yaml.YamlConfigurationSource], and returns them as the file layer
     * of the Ktor configuration. Packaged files keep what Ktor did with them itself: `$VAR` and
     * `"$VAR:default"` references, system properties before the environment, and a file in the working
     * directory when the classpath has none. Only the default base name is layered; another base name is
     * left to Ktor.
     */
    override fun layeredConfig(baseName: String): ApplicationConfig? = layeredConfig(baseName, emptyMap())

    override fun layeredConfig(baseName: String, launchValues: Map<String, LaunchValue>): ApplicationConfig? {
        if (baseName != defaultBaseName()) return null
        val resolved = YamlProfileLoader().loadResolved(
            EnvironmentVariableSubstitutor(),
            resolution = YamlProfileLoader.Resolution.Engine,
            launchValues = launchValues,
        )
        val config = applicationConfigOf(resolved.data)
        return object : ApplicationConfig by config, ConfigSourceDiagnostics {
            override fun sourceDiagnostics(): ConfigSourceDiagnostics.Snapshot = resolved.diagnostics
        }
    }
}

/** Deep merge: maps merge key by key, every other value, lists included, is replaced by [other]. */
private fun mergeTrees(base: Map<String, Any?>, other: Map<String, Any?>): Map<String, Any?> {
    val merged = base.toMutableMap()
    for ((key, value) in other) {
        val existing = merged[key]
        @Suppress("UNCHECKED_CAST")
        merged[key] = if (existing is Map<*, *> && value is Map<*, *>) {
            mergeTrees(existing as Map<String, Any?>, value as Map<String, Any?>)
        } else {
            value
        }
    }
    return merged
}
