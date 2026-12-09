package io.github.darkryh.katalyst.telemetry.model

import kotlinx.serialization.Serializable

/** How an env-var placeholder `${VAR:default}` resolved. */
@Serializable
enum class EnvOutcome { FROM_ENV, USED_DEFAULT, USED_EMPTY }

/**
 * One effective config key. Values are ALWAYS masked on the backend before they reach the wire —
 * the store never transmits raw secrets.
 */
@Serializable
data class ConfigEntry(
    val key: String,
    val maskedValue: String,
    val provenance: String? = null,
    val masked: Boolean = false,
    /** The source omitted this key after its placeholder expanded to an empty string. */
    val unset: Boolean = false,
) {
    /** Preserves construction by clients compiled before the new snapshot flag. */
    @Deprecated("Binary compatibility bridge", level = DeprecationLevel.HIDDEN)
    constructor(
        key: String,
        maskedValue: String,
        provenance: String? = null,
        masked: Boolean = false,
    ) : this(
        key, maskedValue, provenance, masked,
        unset = false,
    )

    /** Preserves calls to the previous data-class copy and its default-argument bridge. */
    @Deprecated("Binary compatibility bridge", level = DeprecationLevel.HIDDEN)
    fun copy(
        key: String = this.key,
        maskedValue: String = this.maskedValue,
        provenance: String? = this.provenance,
        masked: Boolean = this.masked,
    ): ConfigEntry = ConfigEntry(
        key, maskedValue, provenance, masked,
        unset = this.unset,
    )
}

/** One required key's presence, replacing the fatal one-line ConfigException with a checklist. */
@Serializable
data class RequiredKey(
    val key: String,
    val present: Boolean,
)

/** One `${VAR:default}` resolution, flagged red when it fell through to an empty-string fallback. */
@Serializable
data class EnvLedgerEntry(
    val variable: String,
    val outcome: EnvOutcome,
    val maskedValue: String? = null,
)

/**
 * Configuration: browse the effective merged config (secret-masked), see the active profile and
 * where it came from, env-substitution outcomes, the required-key checklist, and per-property
 * binding decisions. All already-free at boot; masking is applied at capture time.
 */
@Serializable
data class ConfigSnapshot(
    val activeProfile: String? = null,
    val profileSource: String? = null,
    val filesLoaded: Map<String, Boolean> = emptyMap(),
    val totalKeys: Int = 0,
    val entries: List<ConfigEntry> = emptyList(),
    val requiredKeys: List<RequiredKey> = emptyList(),
    val envLedger: List<EnvLedgerEntry> = emptyList(),
    val unresolvedEnvVars: List<String> = emptyList(),
    val bindingActive: Boolean = false,
    val bindingErrors: List<String> = emptyList(),
)
