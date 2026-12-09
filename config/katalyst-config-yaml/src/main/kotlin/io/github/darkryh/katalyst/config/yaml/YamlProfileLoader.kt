package io.github.darkryh.katalyst.config.yaml

import org.slf4j.LoggerFactory

/**
 * Loads and merges YAML configuration files based on active profile.
 *
 * **Load Order (highest to lowest priority):**
 * 1. `application-{KATALYST_PROFILE}.yaml` (if KATALYST_PROFILE env var set)
 * 2. `application.yaml` (base configuration)
 *
 * **Example:**
 * ```kotlin
 * val loader = YamlProfileLoader()
 * val config = loader.loadConfiguration()  // Merges base + profile configs
 * ```
 *
 * **Profile Examples:**
 * - Development: `KATALYST_PROFILE=dev` → loads `application-dev.yaml`
 * - Production: `KATALYST_PROFILE=prod` → loads `application-prod.yaml`
 * - Staging: `KATALYST_PROFILE=staging` → loads `application-staging.yaml`
 *
 * @param profileEnvVar Environment variable name for profile selection (default: KATALYST_PROFILE)
 * @param baseConfigFile Base configuration filename (default: application.yaml)
 */
class YamlProfileLoader(
    private val profileEnvVar: String = "KATALYST_PROFILE",
    private val baseConfigFile: String = "application.yaml",
    private val environmentReader: (String) -> String? = { envVar ->
        System.getenv(envVar)
    },
    private val propertyReader: (String) -> String? = { property ->
        System.getProperty(property)
    }
) {
    companion object {
        private val log = LoggerFactory.getLogger(YamlProfileLoader::class.java)
    }

    /**
     * Load and merge YAML configuration files.
     *
     * **Process:**
     * 1. Load base configuration from application.yaml
     * 2. Check for KATALYST_PROFILE environment variable
     * 3. If set, load profile-specific configuration (e.g., application-dev.yaml)
     * 4. Merge profile config into base config (profile values override base)
     * 5. Return merged configuration
     *
     * @return Merged configuration map
     */
    fun loadConfiguration(profileOverride: String? = null): Map<String, Any> =
        loadMerged(profileOverride, substituteEnvironment = true).data

    /**
     * Load and merge YAML configuration files **without** resolving `${VAR}` placeholders.
     *
     * Used by [YamlConfigurationSource], which owns the single substitution pass itself.
     * Substituting here as well would run two passes over the same values and corrupt any
     * resolved value that legitimately contains a literal `${...}` sequence.
     *
     * @return Merged configuration map with placeholders left verbatim
     */
    internal fun loadRawConfiguration(profileOverride: String? = null): Map<String, Any> =
        loadRawWithOrigins(profileOverride).data

    /**
     * Loads the raw merged documents and their origins for [YamlConfigurationSource].
     * That source expands placeholders once, after the profile overlay wins.
     */
    internal fun loadRawWithOrigins(profileOverride: String? = null): Loaded =
        loadMerged(profileOverride, substituteEnvironment = false)

    /** Merged data, profile selection, attempted files, and winning document per dotted path. */
    internal data class Loaded(
        val data: Map<String, Any>,
        val profile: String?,
        val profileSource: String?,
        val files: Map<String, Boolean>,
        val origins: Map<String, String>,
    )

    private fun loadMerged(profileOverride: String?, substituteEnvironment: Boolean): Loaded {
        log.debug("Loading YAML configuration...")
        val baseFile = loadYamlFile(baseConfigFile, substituteEnvironment)
        val base = baseFile.orEmpty()
        val selection = profileOverride?.let { it to "explicit" }
            ?: propertyReader("katalyst.profile")?.let { it to "system-property:katalyst.profile" }
            ?: environmentReader(profileEnvVar)?.let { it to "env:$profileEnvVar" }
        val (profile, source) = selection?.takeIf { it.first.isNotBlank() } ?: (null to null)
        val files = linkedMapOf(baseConfigFile to (baseFile != null))
        if (profile == null) {
            log.info("No active profile set (using default configuration)")
            return Loaded(base, null, null, files, flattenKeys(base).associateWith { baseConfigFile })
        }

        val profileFile = "application-$profile.yaml"
        log.info("Loading profile-specific configuration: $profileFile")
        val overrides = loadYamlFile(profileFile, substituteEnvironment)
        if (overrides.isNullOrEmpty()) {
            throw IllegalStateException("Profile '$profile' requested but $profileFile not found or empty. Add the file or remove the profile.")
        }
        files[profileFile] = true
        val merged = base.merge(overrides)
        val overridden = flattenKeys(overrides)
        val origins = flattenKeys(merged).associateWith { if (it in overridden) profileFile else baseConfigFile }
        logProfileFallbacks(base, overrides, profile)
        logActiveProfile(profile)
        return Loaded(merged, profile, source, files, origins)
    }

    /**
     * Load YAML file from classpath.
     *
     * **Behavior:**
     * - Returns null if the file is absent, so the loader can record that outcome
     * - Parses YAML content using YamlParser
     *
     * @param filename Filename to load from classpath
     * @param substituteEnvironment Whether to resolve `${VAR}` placeholders while parsing
     * @return Parsed YAML as map, or null if not found
     */
    private fun loadYamlFile(filename: String, substituteEnvironment: Boolean): Map<String, Any>? {
        val resource = Thread.currentThread().contextClassLoader?.getResource(filename)
            ?: this::class.java.classLoader.getResource(filename)
            ?: return null

        val content = resource.readText()
        return if (substituteEnvironment) YamlParser.parse(content) else YamlParser.parseRaw(content)
    }

    /**
     * Recursively merge profile configuration into base configuration.
     *
     * **Merge Strategy:**
     * - For nested maps: recursively merge (profile values override base)
     * - For other types: profile values override base values completely
     *
     * **Example:**
     * ```
     * Base:    {a: {x: 1, y: 2}, b: 3}
     * Profile: {a: {y: 20}}
     * Result:  {a: {x: 1, y: 20}, b: 3}
     * ```
     *
     * @param other Profile configuration to merge in
     * @return Merged map with profile values overriding base values
     */
    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any>.merge(other: Map<String, Any>): Map<String, Any> {
        val result = this.toMutableMap()
        for ((key, value) in other) {
            result[key] = when {
                value is Map<*, *> && result[key] is Map<*, *> -> {
                    (result[key] as Map<String, Any>).merge(value as Map<String, Any>)
                }
                else -> value
            }
        }
        return result
    }

    private fun logActiveProfile(profile: String) {
        log.info("Active profile: $profile")
    }

    private fun logProfileFallbacks(base: Map<String, Any>, profile: Map<String, Any>, profileName: String) {
        val baseKeys = flattenKeys(base)
        val profileKeys = flattenKeys(profile)
        val missing = baseKeys.subtract(profileKeys)
        if (missing.isNotEmpty()) {
            log.warn(
                "Profile '{}' is missing {} key(s); falling back to base configuration for those keys",
                profileName,
                missing.size
            )
            log.debug("Fallback keys: {}", missing.joinToString(", "))
        }
    }

    private fun flattenKeys(map: Map<*, *>, prefix: String = ""): Set<String> = buildSet {
        map.forEach { (name, value) ->
            val key = if (prefix.isEmpty()) name.toString() else "$prefix.$name"
            add(key)
            if (value is Map<*, *>) addAll(flattenKeys(value, key))
        }
    }
}
