package io.github.darkryh.katalyst.config.yaml

import io.github.darkryh.katalyst.core.config.ConfigException
import io.github.darkryh.katalyst.core.config.ConfigSourceDiagnostics.Outcome
import io.github.darkryh.katalyst.core.config.ConfigSourceDiagnostics.Placeholder

/**
 * Substitutes environment variables in configuration values.
 *
 * **Syntax:** `${VAR_NAME:defaultValue}`
 *
 * **Examples:**
 * - `${DB_URL}` → Environment variable DB_URL or blank if not set
 * - `${DB_URL:jdbc:postgresql://localhost:5432/db}` → DB_URL or default
 * - `${DB_USER:postgres}` → DB_USER or "postgres"
 * - `${SECRET:}` → SECRET or empty string
 *
 * **Usage:**
 * ```kotlin
 * val substitutor = EnvironmentVariableSubstitutor()
 * val result = substitutor.substitute(configMap)  // Recursively substitutes all values
 * ```
 *
 * **Why This Matters:**
 * Allows externalizing secrets and environment-specific values without committing them to YAML:
 * ```yaml
 * database:
 *   url: ${DB_URL:jdbc:postgresql://localhost:5432/katalyst_db}
 *   username: ${DB_USER:postgres}
 *   password: ${DB_PASSWORD:}
 * jwt:
 *   secret: ${JWT_SECRET:change-me-in-production}
 * ```
 *
 * In production, set environment variables. In development, YAML defaults are used.
 */
open class EnvironmentVariableSubstitutor(
    private val envProvider: (String) -> String? = { name -> System.getProperty(name) ?: System.getenv(name) },
    private val normalizeEnvironmentValues: Boolean = false
) {
    companion object

    /**
     * Recursively substitute environment variables in all map values.
     *
     * **Process:**
     * 1. Iterate through all map values
     * 2. For String values: substitute environment variables
     * 3. For nested Maps: recursively substitute
     * 4. For Lists: substitute each element if it's a String or Map
     * 5. Return map with all substitutions applied
     *
     * @param map Configuration map to process
     * @return Map with environment variables substituted
     */
    fun substitute(map: Map<String, Any>): Map<String, Any> =
        substituteMap(map, omitEmptySubstitutions = false)

    internal fun substituteConfig(
        map: Map<String, Any>,
        placeholders: MutableList<Placeholder>,
        unset: MutableSet<String>,
        omitEmptySubstitutions: Boolean = true,
        requireWholeValues: Boolean = false,
    ): Map<String, Any> = substituteMap(
        map, omitEmptySubstitutions = omitEmptySubstitutions, placeholders = placeholders, unset = unset,
        requireWholeValues = requireWholeValues,
    )

    /** A required `${NAME}` placeholder, the whole value of [path], that has no value and no default. */
    internal class MissingPlaceholderException(val variable: String, val path: String) :
        RuntimeException("Required environment variable \"$variable\" not found for configuration key '$path' and no default value is present")

    @Suppress("UNCHECKED_CAST")
    private fun substituteMap(
        map: Map<*, *>,
        omitEmptySubstitutions: Boolean,
        prefix: String = "",
        placeholders: MutableList<Placeholder>? = null,
        unset: MutableSet<String>? = null,
        requireWholeValues: Boolean = false,
    ): Map<String, Any> = buildMap<Any?, Any?> {
        for ((key, value) in map) {
            val path = if (prefix.isEmpty()) key.toString() else "$prefix.$key"
            val resolved = substituteValue(value, omitEmptySubstitutions, path, placeholders, unset, requireWholeValues)
            if (resolved == "" && value is String && "\${" in value) {
                unset?.add(path)
                if (omitEmptySubstitutions) continue
            }
            put(key, resolved)
        }
    } as Map<String, Any>

    private fun substituteValue(
        value: Any?,
        omitEmptySubstitutions: Boolean,
        path: String,
        placeholders: MutableList<Placeholder>?,
        unset: MutableSet<String>?,
        requireWholeValues: Boolean,
    ): Any? = when (value) {
        is String -> {
            if (requireWholeValues) wholeValuePlaceholder(value)?.let { name ->
                if (envProvider(name) == null) throw MissingPlaceholderException(name, path)
            }
            substitute(value) { variable, outcome -> placeholders?.add(Placeholder(path, variable, outcome)) }
        }
        is Map<*, *> -> substituteMap(value, omitEmptySubstitutions, path, placeholders, unset, requireWholeValues)
        is List<*> -> value.map {
            substituteValue(it, omitEmptySubstitutions, path, placeholders, unset = null, requireWholeValues = requireWholeValues)
        }
        else -> value
    }

    /** The variable of a value that is exactly one `${NAME}` placeholder without a default, else `null`. */
    private fun wholeValuePlaceholder(value: String): String? {
        if (!value.startsWith("\${") || !value.endsWith("}")) return null
        var depth = 0
        for ((index, char) in value.withIndex()) {
            when (char) {
                '{' -> depth++
                '}' -> if (--depth == 0 && index != value.lastIndex) return null
            }
        }
        val expression = value.substring(2, value.length - 1)
        return expression.takeIf { depth == 0 && it.isNotEmpty() && ':' !in it && '{' !in it }
    }

    /**
     * Replace environment variable placeholders in a single string.
     *
     * **Pattern:** `${VAR_NAME:defaultValue}`
     *
     * **Matching Groups:**
     * - Group 1: Variable name (required, e.g., "DB_URL")
     * - Group 2: Default value (optional, e.g., "localhost")
     *
     * **Logic:**
     * - If environment variable exists: use its value
     * - If not exists and default provided: use default
     * - If not exists and no default: use empty string
     *
     * **Examples:**
     * ```
     * Input:  "jdbc:postgresql://${DB_HOST:localhost}:5432/db"
     * Output: "jdbc:postgresql://localhost:5432/db"  (if DB_HOST not set)
     *
     * Input:  "jdbc:postgresql://${DB_HOST:localhost}:5432/db"
     * Output: "jdbc:postgresql://prod-db:5432/db"  (if DB_HOST="prod-db")
     * ```
     *
     * @param value String potentially containing ${VAR:default} patterns
     * @return String with all patterns substituted
     */
    fun substitute(value: String): String = substitute(value) { _, _ -> }

    private fun substitute(value: String, observe: (String, Outcome) -> Unit): String {
        val result = StringBuilder()
        var position = 0
        while (true) {
            val start = value.indexOf("\${", position)
            if (start < 0) {
                result.append(value.substring(position))
                return result.toString()
            }
            result.append(value.substring(position, start))
            var depth = 1
            var end = start + 2
            while (end < value.length && depth > 0) {
                when (value[end]) {
                    '{' -> depth++
                    '}' -> depth--
                }
                end++
            }
            if (depth != 0) throw ConfigException("Unmatched environment placeholder at character $start")
            val expression = value.substring(start + 2, end - 1)
            val separator = expression.indexOf(':')
            val name = if (separator < 0) expression else expression.substring(0, separator)
            if (name.isEmpty()) throw ConfigException("Empty environment variable name at character $start")
            val envValue = envProvider(name)
            val defaultValue = if (separator < 0) "" else expression.substring(separator + 1)
            val resolved = if (envValue != null) sanitizeEnvironmentValue(envValue) else substitute(defaultValue, observe)
            val outcome = when {
                envValue != null -> Outcome.FROM_ENV
                resolved.isEmpty() -> Outcome.USED_EMPTY
                else -> Outcome.USED_DEFAULT
            }
            observe(name, outcome)
            result.append(resolved)
            position = end
        }
    }

    private fun sanitizeEnvironmentValue(rawValue: String): String {
        if (!normalizeEnvironmentValues) {
            return rawValue
        }

        val withoutComment = stripInlineShellComment(rawValue)
        val trimmed = withoutComment.trim()
        return unwrapBalancedQuotes(trimmed)
    }

    private fun stripInlineShellComment(value: String): String {
        var inSingleQuotes = false
        var inDoubleQuotes = false
        var escaped = false

        value.forEachIndexed { index, char ->
            if (escaped) {
                escaped = false
                return@forEachIndexed
            }

            when (char) {
                '\\' -> {
                    escaped = true
                }
                '\'' -> {
                    if (!inDoubleQuotes) {
                        inSingleQuotes = !inSingleQuotes
                    }
                }
                '"' -> {
                    if (!inSingleQuotes) {
                        inDoubleQuotes = !inDoubleQuotes
                    }
                }
                '#' -> {
                    val commentStart = !inSingleQuotes &&
                        !inDoubleQuotes &&
                        (index == 0 || value[index - 1].isWhitespace())
                    if (commentStart) {
                        return value.substring(0, index)
                    }
                }
            }
        }

        return value
    }

    private fun unwrapBalancedQuotes(value: String): String {
        if (value.length < 2) {
            return value
        }
        val first = value.first()
        val last = value.last()
        val isDoubleQuoted = first == '"' && last == '"'
        val isSingleQuoted = first == '\'' && last == '\''
        return if (isDoubleQuoted || isSingleQuoted) {
            value.substring(1, value.length - 1)
        } else {
            value
        }
    }
}
