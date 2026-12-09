package io.github.darkryh.katalyst.aot

import io.github.darkryh.katalyst.di.aot.RuntimeDiscoverySnapshot
import io.github.darkryh.katalyst.golden.assertDiscoveryGolden
import kotlin.test.Test

class RuntimeDiscoverySnapshotTest {
    @Test
    fun `linker fixtures retain their legacy discovery behavior`() {
        val root = "io.github.darkryh.katalyst.aot"
        val scopes = listOf(root, "$root.configfixtures", "$root.relink.one", "$root.relink.two")
        // The earlier discovery listed classes in a hash order that shifts with the number of test classes, so
        // adding a test file reorders them. The plan decides the order now; membership is what stays comparable.
        assertDiscoveryGolden("linker-fixture-discovery", scopes.joinToString(separator = "") {
            RuntimeDiscoverySnapshot.capture(it)
        }, discoveryOrder = false)
    }
}
