package io.github.darkryh.katalyst.di.internal

import io.github.darkryh.katalyst.di.aot.RuntimeDiscoverySnapshot
import io.github.darkryh.katalyst.di.test.TestContainer
import io.github.darkryh.katalyst.core.di.KatalystContainer
import katalyst.ditest.probes.ExternalDependency
import kotlin.reflect.KClass
import io.github.darkryh.katalyst.golden.assertDiscoveryGolden
import kotlin.test.Test

class RuntimeDiscoverySnapshotTest {
    @Test
    fun `scoped DI packages retain their discovery and validation behavior`() {
        val packages = listOf(
            "katalyst.ditest.config",
            "katalyst.ditest.tables",
            "katalyst.ditest.validtable",
            "katalyst.ditest.chartables",
            "katalyst.ditest.persistenceconsumer",
            "katalyst.ditest.routechar",
            "io.github.darkryh.katalyst.di",
        )
        assertDiscoveryGolden("discovery-scopes", packages.joinToString(separator = "") {
            RuntimeDiscoverySnapshot.capture(it)
        } + RuntimeDiscoverySnapshot.capture())
    }

    @Test
    fun `a recovered provider is probed again at the next dependency occurrence`() {
        var attempts = 0
        val container = object : KatalystContainer by TestContainer() {
            override fun contains(type: KClass<*>, qualifier: String?): Boolean {
                if (type != ExternalDependency::class) return false
                if (++attempts == 1) error("provider failed on its first attempt")
                return true
            }
        }
        assertDiscoveryGolden(
            "discovery-live-probes",
            RuntimeDiscoverySnapshot.capture("katalyst.ditest.probes", container = container),
        )
    }
}
