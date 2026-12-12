package io.github.darkryh.katalyst.di.config

import io.github.darkryh.katalyst.core.config.ConfigException
import io.github.darkryh.katalyst.core.config.ConfigProvider
import io.github.darkryh.katalyst.core.config.ConfigSourceDiagnostics

/**
 * Gives the application's configuration the real `-P:key=value` command-line options the Ktor engine already
 * reads, above the configuration files: packaged, then the external directory, then these.
 *
 * Values are used exactly as written, so `-P:app.greeting=cli=value` is `cli=value`. Every conversion
 * (`getInt`, typed binding, ...) reads the text the same way a value from a file is read.
 *
 * @property delegate the provider that supplies the file layers
 * @property overrides command-line values by their dotted key
 */
internal object CommandLineConfigProvider {
    /** Wraps [source] when the arguments carry `-P:` options; otherwise returns it unchanged. */
    fun overlay(source: ConfigProvider, ktorArgs: Array<String>): ConfigProvider {
        if (source is CommandLineLayer) return source
        val options = KatalystCommandLineConfig.commandLineProperties(ktorArgs).toMap()
        if (options.isEmpty()) return source
        // A Ktor option can win over -P when YAML needed it to satisfy a required placeholder.
        val provenance = (source as? ConfigSourceDiagnostics)?.sourceDiagnostics()?.provenance.orEmpty()
        val overrides = options.filterKeys { key ->
            val origin = provenance[key]
            origin == null || !origin.startsWith("command-line:-") || origin == "command-line:-P"
        }
        return if (overrides.isEmpty()) source else layer(source, overrides)
    }

    // An anonymous object, not a class: a ConfigProvider class would be discovered as a bean of its own.
    private fun layer(delegate: ConfigProvider, overrides: Map<String, String>): ConfigProvider =
        object : ConfigProvider, ConfigSourceDiagnostics, CommandLineLayer {

        @Suppress("UNCHECKED_CAST")
        override fun <T> get(key: String, defaultValue: T?): T? {
            val value = overrides[key] ?: return delegate.get(key, defaultValue)
            return when (defaultValue) {
                null, is String -> value
                is Int -> integer(key, value)
                is Long -> long(key, value)
                is Boolean -> boolean(key, value)
                is Double -> value.toDoubleOrNull() ?: invalid(key, "number", value)
                is List<*> -> value.split(',').map { it.trim() }
                else -> throw ConfigException(
                    "Configuration key '$key' has type String, expected ${defaultValue::class.simpleName}",
                )
            } as T
        }

        override fun getString(key: String, default: String): String = overrides[key] ?: delegate.getString(key, default)

        override fun getInt(key: String, default: Int): Int = overrides[key]?.let { integer(key, it) } ?: delegate.getInt(key, default)

        override fun getLong(key: String, default: Long): Long = overrides[key]?.let { long(key, it) } ?: delegate.getLong(key, default)

        override fun getBoolean(key: String, default: Boolean): Boolean =
            overrides[key]?.let { boolean(key, it) } ?: delegate.getBoolean(key, default)

        override fun getList(key: String, default: List<String>): List<String> =
            overrides[key]?.let { value -> value.split(',').map { it.trim() } } ?: delegate.getList(key, default)

        override fun hasKey(key: String): Boolean = key in overrides || delegate.hasKey(key)

        override fun getAllKeys(): Set<String> = delegate.getAllKeys() + overrides.keys

        override fun sourceDiagnostics(): ConfigSourceDiagnostics.Snapshot {
            val base = (delegate as? ConfigSourceDiagnostics)?.sourceDiagnostics()
                ?: ConfigSourceDiagnostics.Snapshot(null, null, emptyMap(), emptyMap(), emptySet(), emptyList())
            return base.copy(
                provenance = base.provenance + overrides.keys.associateWith { "command-line:-P" },
                unsetKeys = base.unsetKeys - overrides.keys,
            )
        }

        private fun integer(key: String, value: String): Int =
            value.trim().toIntOrNull() ?: invalid(key, "integer", value)

        private fun long(key: String, value: String): Long =
            value.trim().toLongOrNull() ?: invalid(key, "long", value)

        private fun boolean(key: String, value: String): Boolean = when (value.trim().lowercase()) {
            "true" -> true
            "false" -> false
            else -> invalid(key, "boolean", value)
        }

        private fun invalid(key: String, type: String, value: String): Nothing =
            throw ConfigException("Configuration key '$key' must be a valid $type, got: $value")
        }
}

/** Marks a provider that already carries the command-line layer. */
internal interface CommandLineLayer
