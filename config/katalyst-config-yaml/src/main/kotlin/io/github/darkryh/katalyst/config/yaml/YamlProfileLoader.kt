package io.github.darkryh.katalyst.config.yaml

import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.NoSuchFileException
import java.nio.file.Path

/**
 * Loads YAML configuration from the classpath and an optional external directory.
 *
 * In increasing order of precedence, deep merges the classpath base, classpath profile,
 * directory base, and directory profile. At least one profile document must be non-empty
 * when a profile is active. The profile can be selected by `katalyst.profile` or `KATALYST_PROFILE`.
 *
 * Set `katalyst.config.dir` or `KATALYST_CONFIG_DIR` to read UTF-8 YAML files from one directory.
 * The system property takes precedence over the environment variable and blank values are ignored.
 * Relative paths use the JVM working directory. A configured path must be an existing directory.
 *
 * @param profileEnvVar Environment variable name for profile selection (default: KATALYST_PROFILE)
 * @param baseConfigFile Base configuration filename (default: application.yaml)
 * @param environmentReader Environment variable lookup for bootstrap settings
 * @param propertyReader System property lookup for bootstrap settings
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
        private const val CONFIG_DIR_PROPERTY = "katalyst.config.dir"
        private const val CONFIG_DIR_ENV = "KATALYST_CONFIG_DIR"
    }

    /**
     * Loads and merges YAML configuration files with environment placeholders resolved.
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
     * That source expands placeholders once after merging the documents.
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
        val directory = resolveConfigDirectory()
        if (directory != null) log.info("Using external YAML configuration directory: {}", directory)
        val baseFile = loadYamlFile(baseConfigFile, substituteEnvironment)
        val base = baseFile.orEmpty()
        val selection = profileOverride?.let { it to "explicit" }
            ?: propertyReader("katalyst.profile")?.let { it to "system-property:katalyst.profile" }
            ?: environmentReader(profileEnvVar)?.let { it to "env:$profileEnvVar" }
        val (profile, source) = selection?.takeIf { it.first.isNotBlank() } ?: (null to null)
        val files = linkedMapOf(baseConfigFile to (baseFile != null))
        val origins = flattenKeys(base).associateWithTo(linkedMapOf()) { baseConfigFile }
        var merged = base

        fun layer(name: String, data: Map<String, Any>?) {
            files[name] = data != null
            if (data != null) {
                merged = merged.merge(data)
                flattenKeys(data).forEach { origins[it] = name }
            }
        }

        val profileFile = profile?.let { "application-$it.yaml" }
        val classpathProfile = profileFile?.let {
            log.info("Loading profile-specific configuration: {}", it)
            loadYamlFile(it, substituteEnvironment).also { data -> layer(it, data) }
        }

        fun loadDirectoryFile(directory: Path, filename: String): Map<String, Any>? {
            val path = directory.resolve(filename).normalize()
            check(path.startsWith(directory)) { "Configuration file '$filename' must be within '$directory'." }
            val data = loadYamlPath(path, substituteEnvironment)
            layer("file:$path", data)
            if (data != null) log.info("Loaded external YAML configuration file: {}", path)
            return data
        }

        if (directory != null) loadDirectoryFile(directory, baseConfigFile)
        val directoryProfile = if (directory != null && profileFile != null) loadDirectoryFile(directory, profileFile) else null
        if (profile == null) {
            log.info("No active profile set (using default configuration)")
        } else {
            if (classpathProfile.isNullOrEmpty() && directoryProfile.isNullOrEmpty()) {
                val searched = directory?.let { " Also searched config directory '$it'." }.orEmpty()
                throw IllegalStateException(
                    "Profile '$profile' requested but $profileFile not found or empty. Add the file or remove the profile.$searched"
                )
            }
            if (directory == null) logProfileFallbacks(base, checkNotNull(classpathProfile), profile)
            log.info("Active profile: {}", profile)
        }
        return Loaded(merged, profile, source, files, flattenKeys(merged).associateWith(origins::getValue))
    }

    internal fun hasConfigDirectory(): Boolean = configDirectorySelection() != null

    private fun configDirectorySelection(): Pair<String, String>? =
        propertyReader(CONFIG_DIR_PROPERTY)?.takeIf { it.isNotBlank() }?.let { it to "system-property:$CONFIG_DIR_PROPERTY" }
            ?: environmentReader(CONFIG_DIR_ENV)?.takeIf { it.isNotBlank() }?.let { it to "env:$CONFIG_DIR_ENV" }

    private fun resolveConfigDirectory(): Path? {
        val (configured, source) = configDirectorySelection() ?: return null
        val directory = try {
            Path.of(configured).toAbsolutePath().normalize()
        } catch (error: InvalidPathException) {
            throw InvalidYamlConfigDirectoryException("Invalid YAML configuration directory '$configured' from $source.", error)
        }
        if (!Files.isDirectory(directory)) {
            throw InvalidYamlConfigDirectoryException(
                "YAML configuration directory '$directory' from $source does not exist or is not a directory."
            )
        }
        return directory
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

        return parse(resource.readText(), substituteEnvironment)
    }

    private fun loadYamlPath(path: Path, substituteEnvironment: Boolean): Map<String, Any>? {
        val content = try {
            Files.readString(path, Charsets.UTF_8)
        } catch (_: NoSuchFileException) {
            return null
        }
        return parse(content, substituteEnvironment)
    }

    private fun parse(content: String, substituteEnvironment: Boolean): Map<String, Any> =
        if (substituteEnvironment) YamlParser.parse(content) else YamlParser.parseRaw(content)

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

internal class InvalidYamlConfigDirectoryException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)
