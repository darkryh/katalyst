package io.github.darkryh.katalyst.gradle

import io.github.darkryh.katalyst.discovery.model.PlanFormat
import org.gradle.testkit.runner.TaskOutcome
import java.io.File
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** `run`, additional launches and the plan sources of a layout. */
class LaunchesTest {
    private fun application(name: String, extra: String = ""): Fixture = Fixture.create(name).apply {
        write("settings.gradle.kts", Sources.SETTINGS)
        write("build.gradle.kts", applicationBuild(testDependencies = false, extra = """
            tasks.withType<JavaExec>().configureEach {
                environment("FIXTURE_EXIT", "true")
                environment("SERVER_PORT", "18997")
            }
            $extra
        """))
        write("src/main/kotlin/fixture/app/Main.kt", Sources.APP)
        write("src/main/kotlin/fixture/worker/Worker.kt", WorkerSources.WORKER)
        write("src/main/resources/application.yaml", Sources.APPLICATION_YAML.replace("SERVER_PORT:18999", "SERVER_PORT:18998"))
    }

    @Test
    fun `run boots on the plan of the main output`() {
        val fixture = application("run")
        val result = fixture.build("run")
        assertEquals(TaskOutcome.SUCCESS, result.task(":run")?.outcome)
        assertContains(result.output, "FIXTURE_GREETER_CREATED")
        assertContains(result.output, "Katalyst discovery path: AOT")
    }

    @Test
    fun `run rejects a classpath entry another plugin added to it`() {
        val fixture = application("extra", extra = """
            tasks.named<JavaExec>("run") { classpath += files("contributed-by-other-plugin") }
        """)
        val failed = fixture.fail("run")
        assertContains(failed.output, "differs from the layout the plan was linked against")
        assertContains(failed.output, "contributed-by-other-plugin")
    }

    @Test
    fun `a classpath carrying two launch plans is rejected rather than resolved by order`() {
        val fixture = application("ambiguous", extra = """
            katalyst { launches { register("worker") { mainClass = "fixture.worker.WorkerKt"; scanPackages = listOf("fixture.worker") } } }
            tasks.named<JavaExec>("run") {
                classpath = files(tasks.named<io.github.darkryh.katalyst.gradle.KatalystAotTask>("katalystAotWorker").flatMap { it.planDirectory }) + classpath
            }
        """)
        val failed = fixture.fail("run")
        assertContains(failed.output, "carries 2 launch plans")
    }

    @Test
    fun `an additional launch has its own plan and boots independently`() {
        val fixture = application("launches", extra = """
            katalyst { launches { register("worker") { mainClass = "fixture.worker.WorkerKt"; scanPackages = listOf("fixture.worker") } } }
        """)
        val result = fixture.build("installDist", "workerJar", "runWorker")
        assertEquals(TaskOutcome.SUCCESS, result.task(":katalystAot")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":katalystAotWorker")?.outcome)
        assertContains(result.output, "FIXTURE_WORKER_CREATED")
        assertFalse("FIXTURE_GREETER_CREATED" in result.output.substringAfter("> Task :runWorker"))
        val main = fixture.file("build/generated/katalyst/aot/main/${PlanFormat.RESOURCE}").readBytes()
        val worker = fixture.file("build/generated/katalyst/aot/launch/worker/${PlanFormat.RESOURCE}").readBytes()
        assertFalse(main.contentEquals(worker), "each launch is linked to its own roots")

        // The launch JAR carries only its own plan and starts on the dependencies of the installed layout.
        val jar = fixture.file("build/libs/fixture-app-1.0-worker.jar")
        ZipFile(jar).use { zip ->
            assertEquals(1, zip.entries().asSequence().count { it.name == PlanFormat.RESOURCE })
        }
        val dependencies = fixture.installedClasspath().drop(1)
        val launch = fixture.launch("java", "-cp", (listOf(jar) + dependencies).joinToString(File.pathSeparator),
            "fixture.worker.WorkerKt")
        assertEquals(0, launch.exitCode, launch.summary)
        assertContains(launch.output, "FIXTURE_WORKER_CREATED", message = launch.summary)
        assertContains(launch.output, "Katalyst discovery path: AOT")

        // The default launch still boots from its installation, with its own roots.
        val installed = fixture.launch(fixture.file("build/install/fixture-app/bin/fixture-app").path)
        assertEquals(0, installed.exitCode, installed.summary)
        assertContains(installed.output, "FIXTURE_GREETER_CREATED", message = installed.summary)
    }

    @Test
    fun `the main class of a launch must match its plan`() {
        val fixture = application("mismatch", extra = """
            katalyst { launches { register("worker") { mainClass = "fixture.worker.WorkerKt"; scanPackages = listOf("fixture.worker") } } }
        """)
        fixture.build("installDist", "workerJar")
        // The default launch plan must not start another main: its start script runs the other class.
        val classpath = fixture.installedClasspath()
        val jar = classpath.first()
        val launch = fixture.launch("java", "-cp", classpath.joinToString(File.pathSeparator), "fixture.worker.WorkerKt")
        assertNotEquals(0, launch.exitCode, launch.summary)
        assertContains(launch.output, "cannot launch fixture.worker.WorkerKt.main", message = launch.summary)
        assertTrue(jar.isFile)
    }
}
