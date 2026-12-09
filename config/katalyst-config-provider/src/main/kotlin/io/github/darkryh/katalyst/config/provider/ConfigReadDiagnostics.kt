package io.github.darkryh.katalyst.config.provider

import io.github.darkryh.katalyst.core.annotation.KatalystInternalApi
import io.github.darkryh.katalyst.core.config.ConfigProvider
import java.util.WeakHashMap

/** Value-free outcomes of required configuration reads. */
@KatalystInternalApi
object ConfigReadDiagnostics {
    private val sources = WeakHashMap<ConfigProvider, MutableMap<String, Boolean>>()

    /** Returns required keys read through the config-provider API and whether they were present. */
    fun requiredKeys(source: ConfigProvider): Map<String, Boolean> = synchronized(sources) {
        sources[source]?.toMap().orEmpty()
    }

    internal fun record(source: ConfigProvider, key: String, present: Boolean) = synchronized(sources) {
        val entries = sources.getOrPut(source) { linkedMapOf() }
        if (entries.size < 512 || key in entries) entries[key] = present
    }
}
