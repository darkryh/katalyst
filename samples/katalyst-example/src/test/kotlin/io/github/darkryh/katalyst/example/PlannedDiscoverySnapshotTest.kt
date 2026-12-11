package io.github.darkryh.katalyst.example

import io.github.darkryh.katalyst.core.annotation.KatalystInternalApi
import io.github.darkryh.katalyst.core.di.KatalystContainerProvider
import io.github.darkryh.katalyst.di.aot.PlannedDiscoverySnapshot
import io.github.darkryh.katalyst.scheduler.telemetry.SchedulerTelemetry
import io.github.darkryh.katalyst.testing.core.katalystTestEnvironment
import io.github.darkryh.katalyst.golden.assertDiscoveryGolden
import io.github.darkryh.katalyst.golden.assertPlannedDiscovery
import kotlin.test.Test

class PlannedDiscoverySnapshotTest {
    // The golden fixture verifies the framework's planned discovery order directly.
    @OptIn(KatalystInternalApi::class)
    @Test
    fun `sample classes keep the discovery and registration order the plan decides`() {
        assertPlannedDiscovery("sample-discovery", PlannedDiscoverySnapshot.capture("io.github.darkryh.katalyst.example"))
    }

    // The golden fixture reads scheduler internals to compare job identity across bootstrap and close.
    @OptIn(KatalystInternalApi::class)
    @Test
    fun `sample boot registers scheduler jobs and releases them at close`() {
        val jobsBeforeBoot = SchedulerTelemetry.jobs().associate { it.name to it.job }
        val stats = katalystTestEnvironment {
            config(sampleJwtTestConfig())
            scan("io.github.darkryh.katalyst.example")
        }.use {
            // The telemetry registry is keyed by name. Compare the job objects to select
            // this boot's registrations when another sample test used the same scheduler.
            SchedulerTelemetry.jobs()
                .filter { jobsBeforeBoot[it.name] !== it.job }
                .sortedBy { it.name }
                .map { stat ->
                    val description = "job ${stat.name} ${stat.kind} ${stat.scheduleDescriptor} tags=${stat.tags}"
                    Triple(description, stat.job?.isActive, stat.job)
                }
        }
        val snapshot = buildString {
            appendLine("# sample boot v1")
            for ((description, wasActive, job) in stats) {
                appendLine("$description active=$wasActive cancelledAfterClose=${job?.isCancelled}")
            }
            appendLine("container after close ${KatalystContainerProvider.currentOrNull() != null}")
        }
        assertDiscoveryGolden("sample-lifecycle", snapshot)
    }
}
