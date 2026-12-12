package io.github.darkryh.katalyst.config.yaml

import io.github.darkryh.katalyst.core.config.ConfigException

/**
 * Ktor's own references in YAML values, which Ktor expanded in the packaged files it loaded itself and which
 * applications therefore rely on (`port: $PORT`, `port: "$PORT:8080"`).
 *
 * A string value that starts with `$` but not with `${` is a reference; `${...}` belongs to
 * [EnvironmentVariableSubstitutor]. The forms and their order follow Ktor's `YamlConfig`:
 * - `$$text` is the literal `$text`;
 * - `$NAME:default` and `$NAME` read the JVM system property, then the environment variable, then the default;
 * - `$NAME` without a default may name another scalar of the same document, whose value is then used;
 * - `$?NAME` is optional and omits the key when nothing is set;
 * - any other unset `$NAME` fails because the variable is required.
 */
internal class KtorReferences(private val lookup: (String) -> String? = { System.getProperty(it) ?: System.getenv(it) }) {
    /** The value a reference or escape resolves to; [value] `null` means the key is omitted. */
    class Resolved(val value: String?)

    /** Whether [value] is a reference or an escape of Ktor's syntax. */
    fun handles(value: String): Boolean = value.startsWith("$") && !value.startsWith("\${")

    /**
     * Replaces every string in the document [root] that [handles] with a [Resolved] marker; other values are
     * kept so a later pass can still expand `${...}` in them. Self references are looked up in [root].
     */
    fun mark(root: Map<String, Any>): Map<String, Any> = markMap(root, root)

    @Suppress("UNCHECKED_CAST")
    private fun markMap(map: Map<*, *>, root: Map<String, Any>): Map<String, Any> =
        map.entries.associate { (key, value) -> key to markValue(value, root) } as Map<String, Any>

    private fun markValue(value: Any?, root: Map<String, Any>): Any? = when (value) {
        is String -> if (handles(value)) Resolved(resolve(root, value, mutableSetOf())) else value
        is Map<*, *> -> markMap(value, root)
        is List<*> -> value.map { markValue(it, root) }
        else -> value
    }

    /** Replaces the markers left in [data] by their values and drops the keys that resolved to nothing, or to an empty string when [omitEmpty]. */
    fun unmark(data: Map<String, Any>, omitEmpty: Boolean = false): Map<String, Any> = unmarkMap(data, omitEmpty)

    @Suppress("UNCHECKED_CAST")
    private fun unmarkMap(map: Map<*, *>, omitEmpty: Boolean): Map<String, Any> = buildMap<Any?, Any?> {
        // Keys keep their YAML type (`2024:` is an Int), exactly as the placeholder pass leaves them.
        for ((key, value) in map) {
            if (value is Resolved && (value.value == null || omitEmpty && value.value.isEmpty())) continue
            put(key, unmarkValue(value, omitEmpty))
        }
    } as Map<String, Any>

    private fun unmarkValue(value: Any?, omitEmpty: Boolean): Any? = when (value) {
        is Resolved -> value.value
        is Map<*, *> -> unmarkMap(value, omitEmpty)
        is List<*> -> value.filterNot { it is Resolved && it.value == null }.map { unmarkValue(it, omitEmpty) }
        else -> value
    }

    private fun resolve(root: Map<String, Any>, value: String, visited: MutableSet<String>): String? {
        if (value.startsWith("$$")) return value.drop(1)
        if (!value.startsWith("$")) return value
        if (!visited.add(value)) throw ConfigException("Cycle detected in references: $visited")

        val reference = value.drop(1)
        val separator = reference.indexOf(':')
        if (separator != -1) return lookup(reference.substring(0, separator)) ?: reference.substring(separator + 1)

        // Ktor's scalars are text, so a number or boolean in the document is referred to by its text.
        val target = path(root, reference)
        if (target != null && target !is Map<*, *> && target !is List<*>) return resolve(root, target.toString(), visited)

        val optional = reference.firstOrNull() == '?'
        val name = if (optional) reference.drop(1) else reference
        return lookup(name) ?: if (optional) null else throw ConfigException(
            "Required environment variable \"$name\" not found and no default value is present",
        )
    }

    private fun path(root: Map<String, Any>, path: String): Any? {
        val parts = path.split('.')
        var current: Any? = root
        for (part in parts) current = (current as? Map<*, *>)?.get(part) ?: return null
        return current
    }
}
