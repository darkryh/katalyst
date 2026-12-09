package io.github.darkryh.katalyst.telemetry.capture

import io.github.darkryh.katalyst.config.provider.ConfigReadDiagnostics
import io.github.darkryh.katalyst.core.config.ConfigProvider
import io.github.darkryh.katalyst.core.config.ConfigSourceDiagnostics
import io.github.darkryh.katalyst.core.di.KatalystContainerProvider
import io.github.darkryh.katalyst.core.di.getOrNull
import io.github.darkryh.katalyst.di.aot.BootstrapInventory
import io.github.darkryh.katalyst.telemetry.model.ConfigEntry
import io.github.darkryh.katalyst.telemetry.model.ConfigSnapshot
import io.github.darkryh.katalyst.telemetry.model.EnvLedgerEntry
import io.github.darkryh.katalyst.telemetry.model.EnvOutcome
import io.github.darkryh.katalyst.telemetry.model.RequiredKey
import io.github.darkryh.katalyst.telemetry.store.TelemetryStore

/** Reports the effective configuration and the source's value-free load ledger. */
class ConfigCapturer : SubsystemCapturer {
    override val id: String = "config"

    override fun install(store: TelemetryStore) {
        store.configProvider = {
            KatalystContainerProvider.currentOrNull()?.getOrNull<ConfigProvider>()?.let(::snapshot)
        }
    }

    internal fun snapshot(provider: ConfigProvider): ConfigSnapshot {
        val source = (provider as? ConfigSourceDiagnostics)?.sourceDiagnostics()
        val placeholders = source?.placeholders.orEmpty()
        val sensitiveKeys = placeholders.filter { SECRET_KEY.containsMatchIn(it.variable) }.mapTo(hashSetOf()) { it.key }
        val unsetKeys = source?.unsetKeys.orEmpty()
        val entries = ArrayList<ConfigEntry>()
        var totalKeys = 0

        for (key in (provider.getAllKeys() + unsetKeys).sorted()) {
            val unset = key in unsetKeys
            val raw = if (unset) null else runCatching { provider.get<Any>(key) }.getOrNull()
            if (raw is Map<*, *>) continue
            totalKeys++
            if (entries.size >= MAX_ENTRIES) continue
            val value = raw?.toString().orEmpty()
            val secret = SECRET_KEY.containsMatchIn(key) || key in sensitiveKeys ||
                SENSITIVE_VALUE.containsMatchIn(value) || (raw is Collection<*> && raw.any { it is Map<*, *> })
            entries += ConfigEntry(
                key = key,
                maskedValue = when {
                    unset -> "(unset)"
                    secret -> "****"
                    else -> value
                },
                provenance = source?.provenance?.get(key),
                masked = secret && !unset,
                unset = unset,
            )
        }

        return ConfigSnapshot(
            activeProfile = source?.profile,
            profileSource = source?.profileSource,
            filesLoaded = source?.filesLoaded.orEmpty(),
            totalKeys = totalKeys,
            entries = entries,
            requiredKeys = ConfigReadDiagnostics.requiredKeys(provider).toSortedMap().map { (key, present) ->
                RequiredKey(key, present)
            },
            envLedger = placeholders.asSequence().map { EnvLedgerEntry(it.variable, EnvOutcome.valueOf(it.outcome.name)) }
                .distinct().take(MAX_ENTRIES).toList(),
            unresolvedEnvVars = placeholders.asSequence()
                .filter { it.outcome == ConfigSourceDiagnostics.Outcome.USED_EMPTY }.map { it.variable }
                .distinct().take(MAX_ENTRIES).toList(),
            bindingActive = (BootstrapInventory.wiring()?.configCount ?: 0) > 0,
            bindingErrors = listOfNotNull(BootstrapInventory.bindingFailure()),
        )
    }

    private companion object {
        private const val MAX_ENTRIES = 512
        private val SECRET_KEY = Regex("secret|password|passwd|token|apikey|api_key|key|credential", RegexOption.IGNORE_CASE)
        private val SENSITIVE_VALUE = Regex("://[^/\\s@]+@|[?;&](?:password|passwd|token|api[_-]?key|secret)=", RegexOption.IGNORE_CASE)
    }
}
