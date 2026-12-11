package io.github.darkryh.katalyst.gradle

import org.gradle.testkit.runner.TaskOutcome
import kotlin.test.Test
import kotlin.test.assertEquals

class GradleDeprecationsTest {
    @Test
    fun `the AOT library and umbrella plugins work together without Gradle deprecations`() {
        val fixture = Fixture.create("gradle-deprecations")
            .write("settings.gradle.kts", Sources.SETTINGS)
            .write("build.gradle.kts", """
                plugins {
                    application
                    id("io.github.darkryh.katalyst.aot")
                    id("io.github.darkryh.katalyst.library")
                    id("io.github.darkryh.katalyst")
                }
            """)
        assertEquals(TaskOutcome.SUCCESS, fixture.build("help").task(":help")?.outcome)
    }
}
