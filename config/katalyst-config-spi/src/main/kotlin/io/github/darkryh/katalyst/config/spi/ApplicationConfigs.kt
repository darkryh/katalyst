package io.github.darkryh.katalyst.config.spi

import io.ktor.server.config.ApplicationConfig
import io.ktor.server.config.MapApplicationConfig

/**
 * Builds an in-memory [ApplicationConfig] from a nested [data] tree such as a parsed document.
 *
 * Nothing is encoded into command-line style `key=value` text, so keys and values may contain
 * any character: `=`, spaces, newlines, or an empty value. Maps nest, lists become Ktor lists
 * (`path.0`, `path.1`, ..., `path.size`) and `null` values are absent. A list always replaces the
 * list at the same path in a lower layer when the trees are merged before conversion, which is
 * why loaders should merge their layers first and call this once.
 */
fun applicationConfigOf(data: Map<String, Any?>): ApplicationConfig =
    MapApplicationConfig(*flatten(data).toTypedArray())

private fun flatten(data: Map<*, *>, prefix: String = ""): List<Pair<String, String>> = buildList {
    data.forEach { (name, value) ->
        if (name != null && value != null) add(prefix, name.toString(), value)
    }
}

private fun MutableList<Pair<String, String>>.add(prefix: String, name: String, value: Any) {
    val path = if (prefix.isEmpty()) name else "$prefix.$name"
    when (value) {
        is Map<*, *> -> addAll(flatten(value, path))
        is Iterable<*> -> {
            val elements = value.filterNotNull()
            elements.forEachIndexed { index, element -> add(path, index.toString(), element) }
            add("$path.size" to elements.size.toString())
        }
        else -> add(path to value.toString())
    }
}
