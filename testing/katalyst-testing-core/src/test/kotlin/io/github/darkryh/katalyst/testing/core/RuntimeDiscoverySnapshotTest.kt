package io.github.darkryh.katalyst.testing.core

import io.github.darkryh.katalyst.core.di.KatalystContainerProvider
import io.github.darkryh.katalyst.di.aot.PlannedDiscoverySnapshot
import io.github.darkryh.katalyst.di.aot.RuntimeDiscoverySnapshot
import io.github.darkryh.katalyst.golden.assertDiscoveryGolden
import io.github.darkryh.katalyst.golden.assertPlannedDiscovery
import io.github.darkryh.katalyst.testing.core.lifecyclehooks.HookExecutionLog
import kotlin.test.Test
import kotlin.test.assertFails

class RuntimeDiscoverySnapshotTest {
    @Test
    fun `feature fixtures retain their scoped discovery behavior`() {
        val base = "io.github.darkryh.katalyst.testing.core"
        val fixtures = listOf(
            "lifecyclehooks", "brokenhook", "migrations", "secondarytypes.appa", "secondarytypes.appb",
            "schemapolicy", "wellknownproperties", "schedulerboot", "configfixtures", "eventhandlers",
        )
        assertDiscoveryGolden("feature-discovery", fixtures.joinToString(separator = "") {
            RuntimeDiscoverySnapshot.capture("$base.$it")
        })
    }

    @Test
    fun `the linked test plan decides what the feature fixtures recorded`() {
        val base = "io.github.darkryh.katalyst.testing.core"
        val fixtures = listOf(
            "lifecyclehooks", "brokenhook", "migrations", "secondarytypes.appa", "secondarytypes.appb",
            "schemapolicy", "wellknownproperties", "schedulerboot", "configfixtures", "eventhandlers",
        )
        assertPlannedDiscovery("feature-discovery", fixtures.joinToString(separator = "") {
            PlannedDiscoverySnapshot.capture("$base.$it")
        })
    }

    @Test
    fun `runtime bootstrap preserves hook order across close and clears state after failure`() {
        val root = "io.github.darkryh.katalyst.testing.core"
        val snapshot = buildString {
            repeat(2) { index ->
                HookExecutionLog.reset()
                katalystTestEnvironment {
                    scan("$root.lifecyclehooks")
                    disableScheduler()
                }.use {
                    appendLine("boot ${index + 1} hooks ${HookExecutionLog.executed.joinToString()}")
                }
                appendLine("boot ${index + 1} hooks after close ${HookExecutionLog.executed.joinToString()}")
                appendLine("boot ${index + 1} container after close ${KatalystContainerProvider.currentOrNull() != null}")
            }
            val error = assertFails {
                katalystTestEnvironment {
                    scan("$root.brokenhook")
                    disableScheduler()
                }.close()
            }
            generateSequence(error) { it.cause }.forEach {
                appendLine("failure ${it.javaClass.name} ${it.message?.let(::stableMessage)}")
            }
            appendLine("container after failed boot ${KatalystContainerProvider.currentOrNull() != null}")
        }
        HookExecutionLog.reset()
        assertDiscoveryGolden("feature-lifecycle", snapshot)
    }

    private fun stableMessage(message: String): String =
        message.lineSequence().map(String::trimEnd).joinToString("\\n")
}
