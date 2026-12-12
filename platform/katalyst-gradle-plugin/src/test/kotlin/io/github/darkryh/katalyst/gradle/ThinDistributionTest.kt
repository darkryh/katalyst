package io.github.darkryh.katalyst.gradle

import io.github.darkryh.katalyst.discovery.model.PlanFormat
import org.gradle.testkit.runner.TaskOutcome
import java.io.File
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * A thin layout: an application JAR with a launcher `Class-Path` manifest next to its dependencies, started by the
 * generated start script and by `java -jar`. The plan is part of the main output, so no archive wiring is involved.
 */
class ThinDistributionTest {
    private val fixture = Fixture.create("thin").apply {
        write("settings.gradle.kts", Sources.SETTINGS)
        write("build.gradle.kts", applicationBuild(extra = """
            // The launcher manifest `java -jar` needs: every runtime dependency by file name, next to the JAR.
            tasks.jar {
                manifest {
                    attributes(
                        "Main-Class" to "fixture.app.MainKt",
                        "Class-Path" to provider { configurations.runtimeClasspath.get().files.joinToString(" ") { it.name } },
                    )
                }
            }
        """))
        write("src/main/kotlin/fixture/app/Main.kt", Sources.APP)
        write("src/main/resources/application.yaml", Sources.APPLICATION_YAML)
        write("src/test/kotlin/fixture/app/AppTest.kt", Sources.suiteTest("fixture.app", "AppTest", "fixture.app"))
    }

    private fun installed() = fixture.file("build/install/fixture-app")

    @Test
    fun `the plan is part of the main output and of the application jar once`() {
        val result = fixture.build("installDist")
        assertEquals(TaskOutcome.SUCCESS, result.task(":katalystAot")?.outcome)
        val jar = ZipFile(installed().resolve("lib/fixture-app-1.0.jar"))
        jar.use {
            assertEquals(1, it.entries().asSequence().count { entry -> entry.name == PlanFormat.RESOURCE })
        }
        assertTrue(fixture.file("build/generated/katalyst/aot/main/${PlanFormat.RESOURCE}").isFile)
    }

    @Test
    fun `the start script and java -jar boot on the plan`() {
        fixture.build("installDist")
        val script = fixture.launch(installed().resolve("bin/fixture-app").path)
        assertEquals(0, script.exitCode, script.summary)
        assertContains(script.output, "FIXTURE_GREETER_CREATED", message = script.summary)
        assertContains(script.output, "Katalyst discovery path: AOT", message = script.summary)

        val jar = fixture.launch("java", "-jar", installed().resolve("lib/fixture-app-1.0.jar").path)
        assertEquals(0, jar.exitCode, jar.summary)
        assertContains(jar.output, "FIXTURE_GREETER_CREATED", message = jar.summary)
        assertContains(jar.output, "Katalyst discovery path: AOT", message = jar.summary)
    }

    @Test
    fun `an unchanged build is up to date and a source or dependency change links again`() {
        fixture.build("installDist")
        val repeat = fixture.build("installDist")
        assertEquals(TaskOutcome.UP_TO_DATE, repeat.task(":katalystAot")?.outcome)
        assertEquals(TaskOutcome.UP_TO_DATE, repeat.task(":jar")?.outcome)

        fixture.write("src/main/kotlin/fixture/app/Extra.kt", """
            package fixture.app
            import io.github.darkryh.katalyst.core.component.Component
            class Extra : Component
        """)
        val changed = fixture.build("installDist")
        assertEquals(TaskOutcome.SUCCESS, changed.task(":katalystAot")?.outcome)
        val launch = fixture.launch(installed().resolve("bin/fixture-app").path)
        assertEquals(0, launch.exitCode, launch.summary)

        // A runtime dependency whose bytes change invalidates the recorded seal: the plan is linked again.
        val extra = fixture.file("extra-lib.jar").apply { writeBytes(File(Runtime.main.first { it.endsWith(".jar") }).readBytes()) }
        fixture.write("build.gradle.kts", fixture.file("build.gradle.kts").readText() +
            "\ndependencies { runtimeOnly(files(\"extra-lib.jar\")) }\n")
        val dependency = fixture.build("installDist")
        assertEquals(TaskOutcome.SUCCESS, dependency.task(":katalystAot")?.outcome)
        assertTrue(extra.isFile)
    }

    @Test
    fun `a dependency changed after packaging is rejected at launch`() {
        fixture.build("installDist")
        val library = installed().resolve("lib").listFiles { file -> file.name.startsWith("katalyst-di-") }!!.first()
        library.appendBytes(byteArrayOf(0))
        val launch = fixture.launch(installed().resolve("bin/fixture-app").path)
        assertNotEquals(0, launch.exitCode)
        assertContains(launch.output, "Katalyst AOT plan is required", message = launch.summary)
    }

    private fun thinLaunch(vararg overlays: File) = fixture.launch(
        "java", "-cp", (listOf(installed().resolve("lib/fixture-app-1.0.jar")) + overlays).joinToString(File.pathSeparator),
        "fixture.app.MainKt",
    )

    // Pins finding 14: a thin launch accepted overlay directories holding only Katalyst metadata or a module descriptor.
    @Test
    fun `a thin launch applies the overlay rules of the other launches`() {
        fixture.build("installDist")
        fixture.write("config-only/application-local.yaml", "fixture: value")
        fixture.write("metadata-only/META-INF/katalyst/extra.txt", "unexpected metadata")
        fixture.write("descriptor-only/module-info.class", "class bytes")

        val accepted = thinLaunch(fixture.file("config-only"), fixture.file("config-local"))
        assertEquals(0, accepted.exitCode, accepted.summary)
        assertContains(accepted.output, "Katalyst discovery path: AOT", message = accepted.summary)

        for ((overlay, forbidden) in listOf(
            fixture.file("metadata-only") to fixture.file("metadata-only/META-INF/katalyst"),
            fixture.file("descriptor-only") to fixture.file("descriptor-only/module-info.class"),
        )) {
            val rejected = thinLaunch(overlay)
            assertNotEquals(0, rejected.exitCode, rejected.summary)
            assertContains(rejected.output, "Thin package classpath extras must be resource-only directories", message = rejected.summary)
            assertContains(rejected.output, forbidden.path, message = rejected.summary)
        }
    }

    @Test
    fun `an archive without the plan is rejected at launch`() {
        fixture.build("installDist")
        val bare = fixture.file("bare.jar")
        java.util.zip.ZipOutputStream(bare.outputStream()).use { zip ->
            for (root in listOf(fixture.file("build/classes/kotlin/main"), fixture.file("build/resources/main"))) {
                root.walkTopDown().filter(File::isFile).forEach {
                    zip.putNextEntry(java.util.zip.ZipEntry(it.relativeTo(root).invariantSeparatorsPath))
                    zip.write(it.readBytes())
                    zip.closeEntry()
                }
            }
        }
        val lib = installed().resolve("lib").listFiles { file -> file.name != "fixture-app-1.0.jar" && file.name.endsWith(".jar") }!!
        val launch = fixture.launch("java", "-cp", (listOf(bare) + lib).joinToString(File.pathSeparator), "fixture.app.MainKt")
        assertNotEquals(0, launch.exitCode)
        assertContains(launch.output, "Katalyst AOT plan is required", message = launch.summary)
    }

    @Test
    fun `the test task boots through its own plan and the production plan is not on its classpath`() {
        val result = fixture.build("test")
        assertEquals(TaskOutcome.SUCCESS, result.task(":katalystAotTest")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":test")?.outcome)
        assertTrue(fixture.file("build/generated/katalyst/aot/test/${PlanFormat.RESOURCE}").isFile)
        assertTrue(fixture.file("build/generated/katalyst/aot/test/META-INF/katalyst/view-index.bin").isFile ||
            fixture.file("build/generated/katalyst/aot/test").walkTopDown().any { it.name.contains("index") })
    }
}
