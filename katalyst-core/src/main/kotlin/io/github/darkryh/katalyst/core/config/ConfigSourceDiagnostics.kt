package io.github.darkryh.katalyst.core.config

/** Optional, value-free metadata exposed by a configuration source. */
interface ConfigSourceDiagnostics {
    /** Where the source obtained its final keys and how it resolved environment placeholders. */
    fun sourceDiagnostics(): Snapshot

    /** A placeholder outcome; this record never contains a resolved or fallback value. */
    data class Placeholder(val key: String, val variable: String, val outcome: Outcome)

    /** The branch taken while expanding a placeholder. */
    enum class Outcome { FROM_ENV, USED_DEFAULT, USED_EMPTY }

    /** Profile selection, attempted files, and origins for the merged configuration. */
    data class Snapshot(
        val profile: String?,
        val profileSource: String?,
        val filesLoaded: Map<String, Boolean>,
        val provenance: Map<String, String>,
        val unsetKeys: Set<String>,
        val placeholders: List<Placeholder>,
    )
}
