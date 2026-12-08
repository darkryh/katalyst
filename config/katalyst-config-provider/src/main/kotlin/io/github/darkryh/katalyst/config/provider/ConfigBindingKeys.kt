package io.github.darkryh.katalyst.config.provider

import io.github.darkryh.katalyst.core.config.ConfigProvider
import io.github.darkryh.katalyst.core.config.StableConfigProvider

/** Indexes stable providers lazily and keeps dynamic providers' per-miss key reads. */
internal object ConfigBindingKeys {
    private val phase = ThreadLocal<Index>()

    fun <T> withPhase(provider: ConfigProvider, bind: () -> T): T {
        if (provider !is StableConfigProvider) return bind()
        val previous = phase.get()
        if (previous?.provider === provider) return bind()
        phase.set(Index(provider))
        return try {
            bind()
        } finally {
            if (previous == null) phase.remove() else phase.set(previous)
        }
    }

    fun nearMiss(provider: ConfigProvider, key: String): String? {
        val wanted = normalize(key)
        val index = phase.get()
        if (index?.provider === provider) return index.find(wanted, key)
        return runCatching {
            provider.getAllKeys().firstOrNull { it != key && normalize(it) == wanted }
        }.getOrNull()
    }

    private fun normalize(key: String): String =
        key.lowercase().filter { it != '-' && it != '_' }

    private class Index(val provider: StableConfigProvider) {
        private val keys by lazy(LazyThreadSafetyMode.NONE) {
            runCatching { provider.getAllKeys().groupBy(::normalize) }.getOrNull().orEmpty()
        }

        fun find(wanted: String, exact: String): String? = keys[wanted]?.firstOrNull { it != exact }
    }
}
