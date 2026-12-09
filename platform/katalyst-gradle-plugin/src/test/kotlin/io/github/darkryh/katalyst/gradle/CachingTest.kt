package io.github.darkryh.katalyst.gradle

import org.gradle.testkit.runner.TaskOutcome
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

/** The linked outputs are reproducible build outputs: cacheable, relocatable and configuration-cache safe. */
class CachingTest {
    private fun application(name: String, cache: java.io.File? = null): Fixture = Fixture.create(name, cache).apply {
        write("settings.gradle.kts", Sources.SETTINGS)
        write("build.gradle.kts", applicationBuild(extra = """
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

    @Test
    fun `a relocated build restores the plans from the build cache and qualifies the jar again`() {
        val cache = Files.createTempDirectory("katalyst-build-cache").toFile()
        val original = application("cache-original", cache)
        original.build("installDist", "test")

        val relocated = original.relocated("cache-relocated")
        val result = relocated.build("installDist", "test")
        assertEquals(TaskOutcome.FROM_CACHE, result.task(":katalystAot")?.outcome)
        assertEquals(TaskOutcome.FROM_CACHE, result.task(":katalystAotTest")?.outcome)

        val launch = relocated.launch(relocated.file("build/install/fixture-app/bin/fixture-app").path)
        assertEquals(0, launch.exitCode, launch.summary)
        val jar = relocated.launch("java", "-jar", relocated.file("build/install/fixture-app/lib/fixture-app-1.0.jar").path)
        assertEquals(0, jar.exitCode, jar.summary)
    }

    @Test
    fun `the configuration cache is reused and every task is up to date`() {
        val fixture = application("configuration-cache")
        val first = fixture.build("--configuration-cache", "installDist", "test")
        assertContains(first.output, "Configuration cache entry stored")
        val second = fixture.build("--configuration-cache", "installDist", "test")
        assertContains(second.output, "Reusing configuration cache")
        for (path in listOf(":katalystAot", ":katalystAotTest", ":jar", ":installDist", ":test")) {
            assertEquals(TaskOutcome.UP_TO_DATE, second.task(path)?.outcome, path)
        }
        fixture.write("src/main/kotlin/fixture/app/Extra.kt", """
            package fixture.app
            import io.github.darkryh.katalyst.core.component.Component
            class Extra : Component
        """)
        val changed = fixture.build("--configuration-cache", "installDist", "test")
        assertContains(changed.output, "Reusing configuration cache")
        assertEquals(TaskOutcome.SUCCESS, changed.task(":katalystAot")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, changed.task(":katalystAotTest")?.outcome)
        val launch = fixture.launch(fixture.file("build/install/fixture-app/bin/fixture-app").path)
        assertEquals(0, launch.exitCode, launch.summary)
    }

    @Test
    fun `a clean build and an incremental build produce the same plan`() {
        val fixture = application("clean")
        fixture.build("installDist")
        val plan = fixture.file("build/generated/katalyst/aot/main/META-INF/katalyst/boot-plan.bin").readBytes()
        fixture.build("clean", "installDist")
        val again = fixture.file("build/generated/katalyst/aot/main/META-INF/katalyst/boot-plan.bin").readBytes()
        assertEquals(plan.toList(), again.toList())
    }
}
