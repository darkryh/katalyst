package io.github.darkryh.katalyst.config.spi

import io.ktor.server.config.ApplicationConfig

/**
 * Pluggable config loader. Implementations reside in format modules
 * (e.g., YAML, HOCON) and are discovered via ServiceLoader.
 */
interface ConfigLoader {
    /**
     * Returns true if this loader can handle the given format or file extension.
     */
    fun supports(format: ConfigFormat): Boolean

    /**
     * Load ApplicationConfig from one or more config sources, respecting
     * Ktor's merge semantics (last wins).
     */
    fun load(paths: List<String>): ApplicationConfig
}

/**
 * Optional interface for loaders that understand profiles.
 */
interface ProfileAwareConfigLoader : ConfigLoader {
    fun defaultBaseName(): String = "application"
    fun profileEnvVar(): String = "KATALYST_PROFILE"

    /**
     * Resolve a list of config paths for the active profile.
     * Typically returns [base, base-profile] when profile is set.
     */
    fun resolveProfiledPaths(baseName: String = defaultBaseName()): List<String>

    /**
     * Resolves the complete layered configuration this loader owns for [baseName], or `null` when the
     * loader supplies no file layer for the server. Katalyst then adds none and Ktor applies its own
     * defaults, exactly as when the arguments choose their own `-config=` file.
     *
     * A loader that returns a value reads its packaged and external layers itself and resolves the
     * active profile and placeholders once, so Ktor never reads the same files a second time with
     * different rules. The result holds the file layer only: Ktor still applies JVM `ktor.*` system
     * properties and real `-P:` command-line options above it.
     */
    fun layeredConfig(baseName: String = defaultBaseName()): ApplicationConfig? = null

    /**
     * Resolves the file layer with the winning launch overrides available for missing required placeholders.
     * [launchValues] maps dotted keys to their winning [LaunchValue].
     * Loaders that do not need launch values can continue to implement [layeredConfig] with one argument.
     */
    fun layeredConfig(baseName: String, launchValues: Map<String, LaunchValue>): ApplicationConfig? =
        layeredConfig(baseName)

}
