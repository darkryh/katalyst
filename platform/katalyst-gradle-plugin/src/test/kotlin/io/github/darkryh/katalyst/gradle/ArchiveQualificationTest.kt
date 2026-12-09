package io.github.darkryh.katalyst.gradle

import org.gradle.testkit.runner.TaskOutcome
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

/** Single-archive packages are qualified as the last action of their archive task. */
class ArchiveQualificationTest {
    private fun application(name: String, shadow: String = ""): Fixture = Fixture.create(name).apply {
        write("settings.gradle.kts", """
            pluginManagement { repositories { gradlePluginPortal(); mavenCentral() } }
            ${Sources.SETTINGS}
        """)
        write("build.gradle.kts", applicationBuild(
            testDependencies = false,
            pluginExtra = """id("com.gradleup.shadow") version "9.2.1"""",
            extra = """
                tasks.shadowJar {
                    mergeServiceFiles()
                    $shadow
                }
            """,
        ))
        write("src/main/kotlin/fixture/app/Main.kt", Sources.APP)
        write("src/main/resources/application.yaml", Sources.APPLICATION_YAML)
    }

    @Test
    fun `an ordinary shadow archive is qualified and boots on the plan`() {
        val fixture = application("shadow")
        val result = fixture.build("shadowJar")
        assertEquals(TaskOutcome.SUCCESS, result.task(":shadowJar")?.outcome)
        assertContains(result.output, "fixture-app-1.0-all.jar qualified for the AOT boot path")
        val launch = fixture.launch("java", "-jar", fixture.file("build/libs/fixture-app-1.0-all.jar").path)
        assertEquals(0, launch.exitCode, launch.summary)
        assertContains(launch.output, "FIXTURE_GREETER_CREATED", message = launch.summary)
        assertContains(launch.output, "Katalyst discovery path: AOT")
    }

    @Test
    fun `relocation fails the archive task instead of producing an archive that cannot boot`() {
        val fixture = application("relocate", shadow = """relocate("kotlinx.coroutines", "shaded.kotlinx.coroutines")""")
        val failed = fixture.fail("shadowJar")
        assertContains(failed.output, "cannot be qualified for the AOT boot path")
        assertContains(failed.output, "remove relocate")
    }

    @Test
    fun `minimization fails the archive task`() {
        val fixture = application("minimize", shadow = "minimize()")
        val failed = fixture.fail("shadowJar")
        assertContains(failed.output, "cannot be qualified for the AOT boot path")
    }

    @Test
    fun `a custom single-archive task is qualified when declared`() {
        val fixture = Fixture.create("custom-fat").apply {
            write("settings.gradle.kts", Sources.SETTINGS)
            write("build.gradle.kts", applicationBuild(testDependencies = false, extra = """
                val fatJar = tasks.register<Jar>("fatJar") {
                    archiveClassifier = "fat"
                    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
                    from(sourceSets.main.get().output)
                    from(provider { configurations.runtimeClasspath.get().map { zipTree(it) } }) {
                        exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/MANIFEST.MF")
                    }
                    manifest { attributes("Main-Class" to "fixture.app.MainKt", "Multi-Release" to "true") }
                }
                katalyst { fatArchive(fatJar) }
            """))
            write("src/main/kotlin/fixture/app/Main.kt", Sources.APP)
            write("src/main/resources/application.yaml", Sources.APPLICATION_YAML)
        }
        val result = fixture.build("fatJar")
        assertContains(result.output, "fixture-app-1.0-fat.jar qualified for the AOT boot path")

        fixture.write("build.gradle.kts", fixture.file("build.gradle.kts").readText().replace(
            "from(sourceSets.main.get().output)", "from(sourceSets.main.get().output)\n exclude(\"fixture/app/Greeter.class\")"))
        val failed = fixture.fail("fatJar")
        assertContains(failed.output, "cannot be qualified for the AOT boot path")
    }
}
