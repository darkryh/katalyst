package io.github.darkryh.katalyst.aot

import io.github.darkryh.katalyst.di.aot.RuntimeDiscoverySnapshot
import io.github.darkryh.katalyst.golden.assertDiscoveryGolden
import kotlin.test.Test

class RuntimeDiscoverySnapshotTest {
    @Test
    fun `linker fixtures retain their legacy discovery behavior`() {
        val root = "io.github.darkryh.katalyst.aot"
        val scopes = listOf(root, "$root.configfixtures", "$root.relink.one", "$root.relink.two")
        assertDiscoveryGolden("linker-fixture-discovery", scopes.joinToString(separator = "") {
            RuntimeDiscoverySnapshot.capture(it)
        })
    }
}
