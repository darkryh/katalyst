package io.github.darkryh.katalyst.config.yaml

import io.github.darkryh.katalyst.core.annotation.KatalystInternalApi
import io.github.darkryh.katalyst.core.component.Component
import io.github.darkryh.katalyst.core.config.ConfigException
import io.github.darkryh.katalyst.core.config.ConfigProvider
import io.github.darkryh.katalyst.core.config.ConfigSourceDiagnostics
import io.github.darkryh.katalyst.core.config.StableConfigProvider
import io.github.darkryh.katalyst.di.config.BootstrapArgsHolder
import io.github.darkryh.katalyst.di.config.KatalystCommandLineConfig
import org.slf4j.LoggerFactory

/**
 * YAML-based configuration provider for Katalyst applications using SnakeYAML.
 *
 * **Implements Component Interface:**
 * This class implements `Component`, but Katalyst does not install it from the
 * classpath automatically. Applications must explicitly pass it to
 * `enableYamlConfiguration()` or `configuration(source)`.
 *
 * [YamlProfileLoader] combines classpath base and profile files with higher-precedence
 * overrides from the optional external configuration directory.
 *
 * **Environment variables are not a precedence layer** and never
 * override a value that the YAML file states literally. They are consulted only to fill
 * `${VAR}` / `${VAR:default}` placeholders that the YAML author wrote. If `application.yaml`
 * contains `url: jdbc:h2:mem:test`, setting `DATABASE_URL` in the environment changes nothing
 * and no warning is emitted — the file value wins. To make a key overridable from the
 * environment, the YAML must opt in by writing it as a placeholder.
 *
 * **Environment Variable Substitution:**
 * YAML values can reference environment variables using `${VAR_NAME:defaultValue}` syntax:
 * ```yaml
 * database:
 *   url: ${DB_URL:jdbc:postgresql://localhost:5432/postgres}
 *   username: ${DB_USERNAME:postgres}
 *   password: ${DB_PASSWORD:}
 * ```
 * Resolution order per placeholder: JVM system property or environment variable → inline default → empty string.
 * A whole-value `${VAR}` or packaged `$VAR` with no default is required after the files merge.
 * A replacement for its exact key from JVM `ktor.*` properties or the current application's launch
 * arguments satisfies the requirement. Other values still resolve from the YAML and its variables.
 * An empty placeholder default (`${VAR:}`) means unset, so Kotlin defaults apply.
 * Substitution runs **exactly once**, after the base and profile documents have been merged.
 * A resolved value that itself contains a literal `${...}` sequence (a password such as
 * `abc${d}ef`, for example) is therefore preserved verbatim and never re-expanded.
 *
 * **Example Profiles:**
 * - Development: `application-dev.yaml` (less strict validation)
 * - Staging: `application-staging.yaml`
 * - Production: `application-prod.yaml` (stricter validation, secrets from env)
 *
 * **Usage in Services:**
 * ```kotlin
 * class DatabaseService(private val config: ConfigProvider) : Service {
 *     fun connect() {
 *         val url = config.getString("database.url")
 *         val user = config.getString("database.username")
 *     }
 * }
 * ```
 *
 * **Bootstrap Usage:**
 * ```kotlin
 * fun main(args: Array<String>) = katalystApplication(args) {
 *     // Load before DI scans components
 *     database(ConfigurationImplementation.loadDatabaseConfig())
 *
 *     enableYamlConfiguration(YamlConfigurationSource())
 *
 *     scanPackages("io.github.darkryh.katalyst.example")
 * }
 * ```
 *
 * **Internal Composition:**
 * Uses YamlProfileLoader for profile-based loading and YamlParser for parsing.
 * This separation allows reusing these components independently.
 */
@OptIn(KatalystInternalApi::class)
class YamlConfigurationSource(
    profileLoader: YamlProfileLoader = YamlProfileLoader(),
    substitutor: EnvironmentVariableSubstitutor = EnvironmentVariableSubstitutor()
) : ConfigProvider, Component, StableConfigProvider, ConfigSourceDiagnostics {
    companion object {
        private val log = LoggerFactory.getLogger(YamlConfigurationSource::class.java)
    }

    private val data: Map<String, Any>
    private val diagnostics: ConfigSourceDiagnostics.Snapshot

    override fun sourceDiagnostics(): ConfigSourceDiagnostics.Snapshot = diagnostics

    init {
        try {
            log.info("Loading YAML configuration...")
            // Documents are merged raw and placeholders expanded once, so a resolved value that
            // contains a literal `${...}` (e.g. a password `abc${d}ef`) is never expanded again.
            val args = BootstrapArgsHolder.current()?.ktorArgs ?: emptyArray()
            val resolved = profileLoader.loadResolved(
                substitutor, launchValues = KatalystCommandLineConfig.launchValues(args),
            )
            data = resolved.data
            diagnostics = resolved.diagnostics
            log.info("✓ Configuration loaded successfully (${data.size} keys)")
        } catch (e: InvalidYamlConfigDirectoryException) {
            throw e
        } catch (e: Exception) {
            throw ConfigException("Failed to load YAML configuration: ${e.message}", e)
        }
    }

    /** Reads a value using the caller's runtime type. */
    inline fun <reified T> get(key: String): T? = get<T>(key, null)

    /** Reads a value using the caller's runtime type with an explicit null fallback. */
    inline fun <reified T> get(key: String, defaultValue: Nothing?): T? {
        val value = (this as ConfigProvider).get<Any>(key) ?: return defaultValue
        return value as? T ?: throw ConfigException(
            "Configuration key '$key' has type ${value::class.simpleName}, expected ${T::class.simpleName}. " +
                "Environment-substituted values are strings."
        )
    }

    override fun <T> get(key: String, defaultValue: T?): T? {
        val value = navigatePath(key) ?: return defaultValue
        if (defaultValue != null) {
            val expectedType = defaultValue::class
            if (!expectedType.isInstance(value)) {
                throw ConfigException(
                    "Configuration key '$key' has type ${value::class.simpleName}, expected ${expectedType.simpleName}"
                )
            }
        }
        @Suppress("UNCHECKED_CAST")
        return value as T
    }

    override fun getString(key: String, default: String): String {
        return when (val value = navigatePath(key)) {
            null -> default
            is String -> value
            else -> value.toString()
        }
    }

    override fun getInt(key: String, default: Int): Int {
        val value = navigatePath(key) ?: return default
        return when (value) {
            is Int -> value
            is Long, is Short, is Byte, is String -> value.toString().toIntOrNull() ?: invalid(key, value)
            else -> invalid(key, value)
        }
    }

    override fun getLong(key: String, default: Long): Long {
        val value = navigatePath(key) ?: return default
        return when (value) {
            is Long -> value
            is Int, is Short, is Byte, is String -> value.toString().toLongOrNull() ?: invalid(key, value)
            else -> invalid(key, value)
        }
    }

    override fun getBoolean(key: String, default: Boolean): Boolean {
        val value = navigatePath(key) ?: return default
        return when (value) {
            is Boolean -> value
            is String -> when (value.lowercase()) {
                "true", "yes", "on", "1" -> true
                "false", "no", "off", "0" -> false
                else -> invalid(key, value)
            }
            is Number -> value.toInt() != 0
            else -> invalid(key, value)
        }
    }

    override fun getList(key: String, default: List<String>): List<String> {
        val value = navigatePath(key) ?: return default
        return when (value) {
            is List<*> -> value.map { it?.toString() ?: "" }
            is String -> value.split(",").map { it.trim() }
            else -> invalid(key, value)
        }
    }

    private fun invalid(key: String, value: Any): Nothing =
        throw ConfigException("Invalid value for configuration key '$key': '$value'")

    override fun hasKey(key: String): Boolean {
        return navigatePath(key) != null
    }

    override fun getAllKeys(): Set<String> {
        val keys = mutableSetOf<String>()
        fun traverse(map: Map<*, *>, prefix: String = "") {
            for ((key, value) in map) {
                val fullKey = if (prefix.isEmpty()) key.toString() else "$prefix.$key"
                keys.add(fullKey)
                if (value is Map<*, *>) {
                    traverse(value, fullKey)
                }
            }
        }
        traverse(data)
        return keys
    }

    /**
     * Navigate nested map using dot notation: "database.url" → data["database"]["url"]
     */
    @Suppress("UNCHECKED_CAST")
    private fun navigatePath(path: String): Any? {
        val parts = path.split(".")
        var current: Any? = data

        for (part in parts) {
            current = when (current) {
                is Map<*, *> -> (current as Map<String, Any>)[part]
                else -> return null
            }
        }

        return current
    }

}
