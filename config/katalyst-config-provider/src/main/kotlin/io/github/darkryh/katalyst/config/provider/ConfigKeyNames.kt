package io.github.darkryh.katalyst.config.provider

import io.github.darkryh.katalyst.core.annotation.KatalystInternalApi

/** Canonical key naming for manual binding and generated configuration plans. */
@KatalystInternalApi
object ConfigKeyNames {
    private val acronymBoundary = Regex("([A-Z]+)([A-Z][a-z])")
    private val upperBoundary = Regex("([a-z0-9])([A-Z])")

    /** Converts a Kotlin constructor parameter name to kebab case. */
    fun kebab(name: String): String =
        name.replace(acronymBoundary, "$1-$2").replace(upperBoundary, "$1-$2").lowercase()
}
