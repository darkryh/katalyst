package io.github.darkryh.katalyst.gradle

import org.gradle.testkit.runner.UnexpectedBuildFailure
import org.gradle.testkit.runner.UnexpectedBuildSuccess
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

class FixtureTest {
    @Test
    fun `unexpected nested failure includes the entire build output`() {
        val fixture = fixture()
        val failure = assertFailsWith<UnexpectedBuildFailure> { fixture.build("failWithOutput") }

        val message = assertNotNull(failure.message)
        assertContains(message, fixture.directory.absolutePath)
        assertContains(message, "failWithOutput")
        assertContains(message, "fixture stdout")
        assertContains(message, "fixture stderr")
        assertContains(message, "intentional nested failure")
        assertContains(message, failure.buildResult.output)
    }

    @Test
    fun `expected failure reports the full output for a wrong reason or a successful build`() {
        val fixture = fixture()
        val wrongReason = assertFailsWith<AssertionError> { fixture.fail("failWithOutput", "expected failure marker") }
        val wrongReasonMessage = assertNotNull(wrongReason.message)
        assertContains(wrongReasonMessage, fixture.directory.absolutePath)
        assertContains(wrongReasonMessage, "expected failure marker")
        assertContains(wrongReasonMessage, "fixture stdout")
        assertContains(wrongReasonMessage, "fixture stderr")
        assertContains(wrongReasonMessage, "intentional nested failure")
        assertContains(wrongReasonMessage, "BUILD FAILED")

        val success = assertFailsWith<UnexpectedBuildSuccess> { fixture.fail("reportEnvironment", "expected failure marker") }
        assertContains(assertNotNull(success.message), success.buildResult.output)
        assertContains(success.buildResult.output, "BUILD SUCCESSFUL")
    }

    @Test
    fun `nested builds use the module TestKit home and a bounded worker pool`() {
        val fixtureClasspathDir = File(checkNotNull(System.getProperty("katalyst.fixture.directory")))
        val expectedHome = fixtureClasspathDir.resolveSibling("testkit").canonicalPath
        val output = fixture().build("reportEnvironment").output

        assertContains(output, "fixture home: $expectedHome")
        assertContains(output, "fixture workers: 3")
    }

    // Pins the CI failure of 7 fixture builds that fetched the Shadow plugin and JUnit from the network while other tasks ran.
    @Test
    fun `nested builds resolve seeded dependencies from the read-only cache and never use the network`() {
        val fixture = Fixture.create("offline")
            .write("settings.gradle", "rootProject.name = 'offline'")
            .write("build.gradle", """
                repositories { mavenCentral() }
                configurations {
                    seeded { canBeConsumed = false }
                    unseeded { canBeConsumed = false }
                }
                dependencies {
                    seeded 'org.junit.jupiter:junit-jupiter:${Runtime.junitVersion}'
                    unseeded 'commons-codec:commons-codec:1.0'
                }
                tasks.register('resolveSeeded') {
                    def files = configurations.seeded
                    doLast { println "seeded files: ${'$'}{files.files.size()}" }
                }
                tasks.register('resolveUnseeded') {
                    def files = configurations.unseeded
                    doLast { println "unseeded files: ${'$'}{files.files.size()}" }
                }
            """)

        assertContains(fixture.build("resolveSeeded").output, "seeded files: ")
        val failure = assertFailsWith<UnexpectedBuildFailure> { fixture.build("resolveUnseeded") }
        assertContains(assertNotNull(failure.message), "offline mode")
    }

    private fun fixture() = Fixture.create("diagnostics")
        .write("settings.gradle", "rootProject.name = 'diagnostics'")
        .write("build.gradle", """
            tasks.register('failWithOutput') {
                doLast {
                    println 'fixture stdout'
                    System.err.println 'fixture stderr'
                    throw new GradleException('intentional nested failure')
                }
            }
            tasks.register('reportEnvironment') {
                def home = gradle.gradleUserHomeDir.canonicalPath
                def workers = gradle.startParameter.maxWorkerCount
                doLast {
                    println "fixture home: ${'$'}home"
                    println "fixture workers: ${'$'}workers"
                }
            }
        """)
}
