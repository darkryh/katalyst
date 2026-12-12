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
 * - any other unset `$NAME` must be satisfied after the files have been merged.
 */
internal class KtorReferences(
    private val file: String,
    private val lookup: (String) -> String? = { System.getProperty(it) ?: System.getenv(it) },
) {
    private sealed interface Reference

    /** The value a reference or escape resolves to; [value] `null` means the key is omitted. */
    class Resolved(val value: String?) : Reference

    /** An unset required reference, for validation once all file layers have been merged. */
    class Required(val variable: String, val file: String) : Reference

    /** Marks Ktor references and escapes in [root]. Self references are looked up in that document. */
    fun mark(root: Map<String, Any>): Map<String, Any> = markMap(root, root)

    @Suppress("UNCHECKED_CAST")
    private fun markMap(map: Map<*, *>, root: Map<String, Any>): Map<String, Any> =
        map.entries.associate { (key, value) -> key to markValue(value, root) } as Map<String, Any>

    private fun markValue(value: Any?, root: Map<String, Any>): Any? = when (value) {
        is String -> if (value.startsWith("$") && !value.startsWith("\${")) resolve(root, value, mutableSetOf()) else value
        is Map<*, *> -> markMap(value, root)
        is List<*> -> value.map { markValue(it, root) }
        else -> value
    }

    private fun resolve(root: Map<String, Any>, value: String, visited: MutableSet<String>): Reference {
        if (value.startsWith("$$")) return Resolved(value.drop(1))
        if (!value.startsWith("$")) return Resolved(value)
        if (!visited.add(value)) throw ConfigException("Cycle detected in references: $visited")

        val reference = value.drop(1)
        val separator = reference.indexOf(':')
        if (separator != -1) return Resolved(lookup(reference.substring(0, separator)) ?: reference.substring(separator + 1))

        // Ktor's scalars are text, so a number or boolean in the document is referred to by its text.
        val target = path(root, reference)
        if (target != null && target !is Map<*, *> && target !is List<*>) return resolve(root, target.toString(), visited)

        val optional = reference.firstOrNull() == '?'
        val name = if (optional) reference.drop(1) else reference
        val resolved = lookup(name)
        return if (resolved != null || optional) Resolved(resolved) else Required(name, file)
    }

    private fun path(root: Map<String, Any>, path: String): Any? {
        val parts = path.split('.')
        var current: Any? = root
        for (part in parts) current = (current as? Map<*, *>)?.get(part) ?: return null
        return current
    }
}
