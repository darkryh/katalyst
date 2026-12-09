package io.github.darkryh.katalyst.di.internal

import io.github.darkryh.katalyst.di.aot.PlannedDiscoverySnapshot
import io.github.darkryh.katalyst.di.aot.RuntimeDiscoverySnapshot
import io.github.darkryh.katalyst.di.test.TestContainer
import io.github.darkryh.katalyst.core.di.KatalystContainer
import katalyst.ditest.probes.ExternalDependency
import kotlin.reflect.KClass
import io.github.darkryh.katalyst.golden.assertDiscoveryGolden
import io.github.darkryh.katalyst.golden.assertPlannedDiscovery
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
    fun `the linked test plan decides what the scoped DI goldens recorded`() {
        val packages = listOf(
            "katalyst.ditest.config",
            "katalyst.ditest.tables",
            "katalyst.ditest.validtable",
            "katalyst.ditest.chartables",
            "katalyst.ditest.persistenceconsumer",
            "katalyst.ditest.routechar",
            "io.github.darkryh.katalyst.di",
        )
        assertPlannedDiscovery("discovery-scopes", packages.joinToString(separator = "") {
            PlannedDiscoverySnapshot.capture(it)
        } + PlannedDiscoverySnapshot.capture())
    }

    @Test
    fun `a recovered provider is probed again at the next dependency occurrence`() {
        assertDiscoveryGolden(
            "discovery-live-probes",
            RuntimeDiscoverySnapshot.capture("katalyst.ditest.probes", container = failsOnceThenAnswers()),
        )
    }

    @Test
    fun `the linked plan probes a recovered provider at the next dependency occurrence`() {
        assertPlannedDiscovery(
            "discovery-live-probes",
            PlannedDiscoverySnapshot.capture("katalyst.ditest.probes", container = failsOnceThenAnswers()),
        )
    }

    private fun failsOnceThenAnswers(): KatalystContainer {
        var attempts = 0
        return object : KatalystContainer by TestContainer() {
            override fun contains(type: KClass<*>, qualifier: String?): Boolean {
                if (type != ExternalDependency::class) return false
                if (++attempts == 1) error("provider failed on its first attempt")
                return true
            }
        }
    }
}
