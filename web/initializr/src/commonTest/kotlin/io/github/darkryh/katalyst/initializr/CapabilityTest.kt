package io.github.darkryh.katalyst.initializr

import io.github.darkryh.katalyst.initializr.generate.ProjectGenerator
import io.github.darkryh.katalyst.initializr.model.Capability
import io.github.darkryh.katalyst.initializr.model.Engine
import io.github.darkryh.katalyst.initializr.model.Feature
import io.github.darkryh.katalyst.initializr.model.FeatureSelection
import io.github.darkryh.katalyst.initializr.model.ProjectConfig
import io.github.darkryh.katalyst.initializr.model.isCapabilityOn
import io.github.darkryh.katalyst.initializr.model.toggleCapability
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CapabilityTest {
    @Test
    fun defaultSelectionHasEveryCapabilityOn() {
        val sel = FeatureSelection.DEFAULT
        Capability.entries.forEach { assertTrue(sel.isCapabilityOn(it), "${it.title} should be on by default") }
    }

    @Test
    fun togglingDatabaseOffRemovesPersistenceAndMigrations() {
        val off = FeatureSelection.DEFAULT.toggleCapability(Capability.DATABASE)
        assertFalse(off.isCapabilityOn(Capability.DATABASE))
        assertFalse(Feature.PERSISTENCE in off.features)
        assertFalse(Feature.MIGRATIONS in off.features)
        // Other capabilities are untouched.
        assertTrue(off.isCapabilityOn(Capability.SCHEDULED_JOBS))
        assertTrue(off.isCapabilityOn(Capability.MONITORING))
    }

    @Test
    fun togglingDatabaseBackOnRestoresBothStarters() {
        val toggled = FeatureSelection.DEFAULT
            .toggleCapability(Capability.DATABASE)
            .toggleCapability(Capability.DATABASE)
        assertTrue(Feature.PERSISTENCE in toggled.features)
        assertTrue(Feature.MIGRATIONS in toggled.features)
    }

    @Test
    fun singleFeatureCapabilitiesMapToTheirStarter() {
        assertEquals(setOf(Feature.SCHEDULER), Capability.SCHEDULED_JOBS.bundled)
        assertEquals(setOf(Feature.WEBSOCKETS), Capability.REALTIME.bundled)
        assertEquals(setOf(Feature.OBSERVABILITY), Capability.MONITORING.bundled)

        val minimal = FeatureSelection(features = emptySet())
        assertFalse(minimal.isCapabilityOn(Capability.REALTIME))
        val withRealtime = minimal.toggleCapability(Capability.REALTIME)
        assertTrue(withRealtime.isCapabilityOn(Capability.REALTIME))
        assertEquals(setOf(Feature.WEBSOCKETS), withRealtime.features)
    }

    @Test
    fun eachCapabilityCombinationMapsToPublishedStartersOnEveryWebEngine() {
        val artifacts = mapOf(
            Capability.DATABASE to setOf("katalyst-starter-persistence", "katalyst-starter-migrations"),
            Capability.SCHEDULED_JOBS to setOf("katalyst-starter-scheduler"),
            Capability.REALTIME to setOf("katalyst-starter-websockets"),
            Capability.MONITORING to setOf("katalyst-starter-observability"),
        )
        val starterDependency = Regex("""implementation\("io\.github\.darkryh\.katalyst:(katalyst-starter-[\w-]+)"\)""")
        for (engine in Engine.entries) {
            for (mask in 0 until (1 shl Capability.entries.size)) {
                val wanted = Capability.entries.filter { (mask and (1 shl it.ordinal)) != 0 }
                val base = FeatureSelection(engine = engine, features = emptySet())
                val selected = wanted.fold(base, FeatureSelection::toggleCapability)
                assertEquals(wanted, Capability.entries.filter(selected::isCapabilityOn))
                val gradle = ProjectGenerator.generate(ProjectConfig.DEFAULT.copy(selection = selected))
                    .single { it.path == "build.gradle.kts" }.content
                val expected = setOf("katalyst-starter-web", "katalyst-starter-engine-${engine.id}") +
                    wanted.flatMap(artifacts::getValue)
                assertEquals(expected, starterDependency.findAll(gradle).map { it.groupValues[1] }.toSet())
                assertEquals(base, wanted.fold(selected, FeatureSelection::toggleCapability))
            }
        }
    }
}
