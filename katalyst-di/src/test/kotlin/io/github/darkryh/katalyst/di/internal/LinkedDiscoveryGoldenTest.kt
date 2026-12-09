package io.github.darkryh.katalyst.di.internal

import io.github.darkryh.katalyst.di.aot.PlannedDiscoverySnapshot
import io.github.darkryh.katalyst.di.test.TestContainer
import io.github.darkryh.katalyst.core.di.KatalystContainer
import katalyst.ditest.probes.ExternalDependency
import kotlin.reflect.KClass
import io.github.darkryh.katalyst.golden.assertPlannedDiscovery
import kotlin.test.Test

/** The goldens recorded before runtime discovery was removed remain the expectation of what a plan decides. */
class LinkedDiscoveryGoldenTest {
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
