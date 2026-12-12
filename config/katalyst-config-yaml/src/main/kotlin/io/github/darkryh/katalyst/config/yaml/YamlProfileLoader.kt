package io.github.darkryh.katalyst.config.yaml

import io.github.darkryh.katalyst.config.spi.LaunchValue
import io.github.darkryh.katalyst.core.config.ConfigException
import io.github.darkryh.katalyst.core.config.ConfigSourceDiagnostics
import org.slf4j.LoggerFactory
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.NoSuchFileException
import java.nio.file.Path

/**
 * Loads YAML configuration from the classpath and an optional external directory.
 *
 * In increasing order of precedence, deep merges the classpath base, classpath profile,
 * directory base, and directory profile. Documents are UTF-8, may start with a BOM, and are
 * limited to [YamlParser.MAX_DOCUMENT_SIZE] bytes. Empty documents contribute no settings.
 * At least one profile document must be non-empty when a profile is active. The profile is
 * selected by the first non-blank of an explicit override, `katalyst.profile` and `KATALYST_PROFILE`.
 * Every consumer of YAML configuration (the DI provider and the Ktor engine) resolves it here, so
 * they always agree on the profile, the layers and the placeholder values.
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
     * The documents are merged first and placeholders are expanded once afterwards, exactly as
     * [YamlConfigurationSource] does. A placeholder that resolves to an empty string yields an empty value.
     *
     * @return Merged configuration map
     */
    fun loadConfiguration(profileOverride: String? = null): Map<String, Any> =
        loadResolved(EnvironmentVariableSubstitutor(), profileOverride, Resolution.Plain).data

    /**
     * Load and merge YAML configuration files **without** resolving `${VAR}` placeholders.
     *
     * @return Merged configuration map with placeholders left verbatim
     */
    internal fun loadRawConfiguration(profileOverride: String? = null): Map<String, Any> =
        loadRawWithOrigins(profileOverride).data

    /** Loads the raw merged documents and their origins; placeholders stay unexpanded. */
    internal fun loadRawWithOrigins(profileOverride: String? = null): Loaded = loadMerged(profileOverride)

    /**
     * Loads the merged documents and expands placeholders exactly once, after merging, so a value
     * that legitimately contains a literal `${...}` sequence is never expanded a second time.
     */
    internal fun loadResolved(
        substitutor: EnvironmentVariableSubstitutor,
        profileOverride: String? = null,
        resolution: Resolution = Resolution.Application,
        launchValues: Map<String, LaunchValue> = emptyMap(),
    ): Resolved {
        val launch = resolution != Resolution.Plain
        val omitEmpty = resolution == Resolution.Application
        val loaded = loadMerged(profileOverride, launch)
        val placeholders = mutableListOf<ConfigSourceDiagnostics.Placeholder>()
        val unset = linkedSetOf<String>()
        val launchOrigins = linkedMapOf<String, String>()
        val data = try {
            substitutor.substituteConfig(
                loaded.data, placeholders, unset, omitEmptySubstitutions = omitEmpty, requireWholeValues = launch,
                launchValues = launchValues, launchOrigins = launchOrigins,
            )
        } catch (error: EnvironmentVariableSubstitutor.MissingPlaceholderException) {
            val origin = (error.file ?: loaded.origins[error.path])?.let { " (from $it)" }.orEmpty()
            throw ConfigException(
                "Required environment variable \"${error.variable}\" not found for configuration key '${error.path}'$origin. " +
                    "Set the variable or give the placeholder a default, for example \${${error.variable}:default}.",
            )
        }
        return Resolved(
            data,
            ConfigSourceDiagnostics.Snapshot(
                loaded.profile, loaded.profileSource, loaded.files, loaded.origins + launchOrigins,
                unset.toSet(), placeholders.toList(),
            ),
        )
    }

    /**
     * How the merged documents are resolved. [Application] and [Engine] are what the application's configuration
     * provider and the Ktor engine read. After merging the files, an unset whole-value `${NAME}` or packaged
     * `$NAME` requires a launch override of the key. Packaged files keep Ktor's references and its
     * working-directory fallback. The only difference in file resolution is how an empty result is handled. For the application an
     * empty placeholder (`${VAR:}`, `$VAR:`) means unset: the key is absent, so Kotlin defaults apply. The engine
     * keeps the empty string, as Ktor did, and only reads `ktor.*` keys. [Plain] only expands placeholders.
     */
    internal enum class Resolution { Plain, Application, Engine }

    /** Merged data, profile selection, attempted files, and winning document per dotted path. */
    internal data class Loaded(
        val data: Map<String, Any>,
        val profile: String?,
        val profileSource: String?,
        val files: Map<String, Boolean>,
        val origins: Map<String, String>,
    )

    /** Placeholder-resolved data with the diagnostics that explain where each value came from. */
    internal data class Resolved(val data: Map<String, Any>, val diagnostics: ConfigSourceDiagnostics.Snapshot)

    /** The profile file names this loader would read for [baseName], without reading any of them. */
    internal fun profiledFileNames(baseName: String = baseConfigFile): List<String> =
        listOf("$baseName.yaml") + listOfNotNull(selectProfile(null)?.first?.let { "$baseName-$it.yaml" })

    private fun loadMerged(
        profileOverride: String?,
        launch: Boolean = false,
    ): Loaded {
        log.debug("Loading YAML configuration...")
        val directory = resolveConfigDirectory()
        if (directory != null) log.info("Using external YAML configuration directory: {}", directory)
        // Ktor read a packaged file from the working directory when the classpath had none, unless an
        // external directory was configured.
        val packaged = PackagedYaml(launch, launch && directory == null)
        val baseFile = packaged.load(baseConfigFile)
        val base = baseFile.orEmpty()
        val (profile, source) = selectProfile(profileOverride) ?: (null to null)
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
            packaged.load(it).also { data -> layer(it, data) }
        }

        fun loadDirectoryFile(directory: Path, filename: String): Map<String, Any>? {
            val path = directory.resolve(filename).normalize()
            check(path.startsWith(directory)) { "Configuration file '$filename' must be within '$directory'." }
            val data = loadYamlPath(path)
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

    /** The first non-blank profile among the explicit override, the system property and the environment. */
    private fun selectProfile(profileOverride: String?): Pair<String, String>? =
        profileOverride?.takeIf { it.isNotBlank() }?.let { it to "explicit" }
            ?: propertyReader("katalyst.profile")?.takeIf { it.isNotBlank() }?.let { it to "system-property:katalyst.profile" }
            ?: environmentReader(profileEnvVar)?.takeIf { it.isNotBlank() }?.let { it to "env:$profileEnvVar" }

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

    /** Reads packaged documents, and distinguishes a missing resource from an empty document. */
    private inner class PackagedYaml(private val launch: Boolean, private val workingDirectory: Boolean) {
        fun load(filename: String): Map<String, Any>? {
            val resource = Thread.currentThread().contextClassLoader?.getResource(filename)
                ?: this@YamlProfileLoader::class.java.classLoader.getResource(filename)
            val document = when {
                resource != null -> readYaml("classpath:$filename", resource::openStream)
                workingDirectory -> {
                    val path = Path.of(filename).toAbsolutePath().normalize()
                    if (Files.isRegularFile(path)) loadYamlPath(path) else null
                }
                else -> null
            }
            return if (document == null || !launch) document else KtorReferences(filename).mark(document)
        }
    }

    private fun loadYamlPath(path: Path): Map<String, Any>? =
        readYaml("file:$path") {
            try {
                Files.newInputStream(path)
            } catch (_: NoSuchFileException) {
                null
            }
        }

    /**
     * Reads at most [YamlParser.MAX_DOCUMENT_SIZE] bytes, so an oversized file is rejected without
     * being loaded into memory, and parses them as strict UTF-8. Failures name [source].
     */
    private fun readYaml(source: String, openStream: () -> InputStream?): Map<String, Any>? {
        val content = try {
            val bytes = (openStream() ?: return null).use { it.readNBytes(YamlParser.MAX_DOCUMENT_SIZE + 1) }
            if (bytes.size > YamlParser.MAX_DOCUMENT_SIZE) {
                throw ConfigException(
                    "YAML configuration '$source' is larger than the ${YamlParser.MAX_DOCUMENT_SIZE} byte limit. " +
                        "Split it into profile files or remove content that does not belong in configuration."
                )
            }
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF")
        } catch (error: IOException) {
            throw ConfigException("Could not read YAML configuration '$source' as UTF-8: ${error.message}", error)
        }

        // SnakeYAML rejects a tab on an otherwise blank line, but such a file holds no settings.
        if (content.lineSequence().all { it.isBlank() || it.trimStart().startsWith('#') }) return emptyMap()

        return try {
            YamlParser.parseRaw(content)
        } catch (error: ConfigException) {
            throw ConfigException("Invalid YAML configuration '$source': ${error.message}")
        }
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
