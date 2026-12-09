package io.github.darkryh.katalyst.di

import io.github.darkryh.katalyst.core.annotation.KatalystInternalApi
import io.ktor.server.application.Application
import io.ktor.util.AttributeKey

/** The ordered Katalyst module installation for one Ktor application. */
@KatalystInternalApi
object KtorInstallationReport {
    private val boundKey = AttributeKey<BoundAddresses>("KatalystBoundAddresses")

    /** The first listening HTTP and HTTPS connectors, when present. */
    data class BoundAddresses(val host: String?, val port: Int?, val sslPort: Int?)

    /** Reads resolved engine ports after the server reports readiness. */
    fun boundAddresses(application: Application): BoundAddresses? = application.attributes.getOrNull(boundKey)

    internal fun recordBoundAddresses(application: Application, addresses: BoundAddresses) {
        application.attributes.put(boundKey, addresses)
    }

    private val key = AttributeKey<Snapshot>("KatalystModuleInstallation")

    /** A module's declared order and whether its installer returned successfully. */
    data class Entry(val module: String, val kind: String, val order: Int, val installed: Boolean)

    /** Installation entries and duplicate registrations skipped by identity. */
    data class Snapshot(val entries: List<Entry>, val duplicates: List<String>)

    /** Reads the application-owned report without draining the module registry. */
    fun snapshot(application: Application): Snapshot? = application.attributes.getOrNull(key)

    internal fun record(application: Application, snapshot: Snapshot) {
        application.attributes.put(key, snapshot)
    }
}
