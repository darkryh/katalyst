package io.github.darkryh.katalyst.gradle

import org.gradle.testkit.runner.TaskOutcome
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NativeImageTest {
    private val native = """id("org.graalvm.buildtools.native")"""

    private fun application(
        plugin: String = native,
        first: Boolean = false,
        extra: String = "",
        cache: File? = null,
    ) = Fixture.create("native", cache).apply {
        withNativePlugin = plugin.isNotEmpty()
        write("settings.gradle.kts", Sources.SETTINGS)
        val build = applicationBuild(pluginExtra = if (first) "" else plugin, extra = extra)
        write("build.gradle.kts", if (first) build.replace("plugins {", "plugins { $plugin") else build)
        write("src/main/kotlin/fixture/app/Main.kt", Sources.APP)
        write("src/main/kotlin/outside/Dto.kt", """
            package outside
            import kotlinx.serialization.Serializable
            @Serializable data class Message(val id: Int)
            @Serializable object Empty
            @Serializable enum class Kind { ONE, TWO }
        """)
        write("src/main/resources/application.yaml", Sources.APPLICATION_YAML)
    }

    @Test
    fun `native metadata is opt in`() {
        assertFalse(application("").hasTask("katalystNative"))
    }

    @Test
    fun `both plugin orders verify the image and reuse configuration without GraalVM`() {
        for (first in listOf(false, true)) {
            val fixture = application(first = first)
            val args = arrayOf("--configuration-cache", "katalystNative", "jar")
            fixture.build(*args)
            val result = fixture.build(*args)
            assertContains(result.output, "Reusing configuration cache")
            assertEquals(TaskOutcome.UP_TO_DATE, result.task(":katalystNative")?.outcome)
            val output = fixture.file("build/generated/katalyst/native/META-INF")
            assertTrue(output.resolve("katalyst/native.stamp").isFile)
            val metadata = output.resolve("native-image/fixture/fixture-app/reachability-metadata.json").readText()
            for (name in listOf("KatalystCallSites", "outside.Message", "outside.Empty", "outside.Kind", "serializer")) {
                assertContains(metadata, name)
            }
            assertFalse("allDeclaredMethods" in metadata)
            // Generated code names the service directly.
            assertFalse("fixture.app.Greeter" in metadata)
            java.util.jar.JarFile(fixture.file("build/libs/fixture-app-1.0.jar")).use {
                assertEquals(null, it.getEntry("META-INF/katalyst/native.stamp"))
            }
        }
    }

    @Test
    fun `nativeCompile requires verification and a relocated build restores the receipt`() {
        val original = application(
            extra = "graalvmNative.metadataRepository.enabled.set(false)",
            cache = Files.createTempDirectory("native-cache").toFile(),
        )
        val graph = original.build("nativeCompile", "--dry-run").output
        assertContains(graph, ":katalystNative SKIPPED")
        original.build("katalystNative")
        val copy = original.relocated("native")
        val result = copy.build("katalystNative")
        assertEquals(TaskOutcome.FROM_CACHE, result.task(":katalystNative")?.outcome)
        assertTrue(copy.file("build/generated/katalyst/native/META-INF/katalyst/native.stamp").isFile)
    }

    @Test
    fun `a different image entry point cannot reuse the default plan`() {
        val fixture = application(extra = """
            graalvmNative.binaries.named("main") { mainClass.set("fixture.worker.WorkerKt") }
        """)
        fixture.fail("katalystNative", "differs from production plan fixture.app.MainKt")
    }

    @Test
    fun `a dependency excluded from the runtime classpath is not part of the image`() {
        val fixture = application(extra = """
            dependencies { implementation(project(":direct")) }
            configurations.runtimeClasspath { exclude(module = "transitive") }
        """)
        fixture.write("settings.gradle.kts", Sources.SETTINGS + "\ninclude(\"direct\", \"transitive\")\n")
        fixture.write("direct/build.gradle.kts", "plugins { `java-library` }\ndependencies { api(project(\":transitive\")) }")
        fixture.write("transitive/build.gradle.kts", "plugins { `java-library` }")
        assertEquals(TaskOutcome.SUCCESS, fixture.build("katalystNative").task(":katalystNative")?.outcome)
    }

    @Test
    fun `an unlinked image input is not silently removed`() {
        val fixture = application(extra = """
            graalvmNative.binaries.named("main") { classpath.from("extra") }
        """)
        fixture.write("extra/Unlinked.class", "stale")
        fixture.fail("katalystNative", "runtime classpath differs from the linked application")
    }

    @Test
    fun `native verification rejects a changed generated class`() {
        val fixture = application(extra = """
            tasks.named("katalystAot") {
                val output = layout.buildDirectory.dir("generated/katalyst/aot/main")
                doLast { output.get().asFile.walk().first { it.extension == "class" }.appendText("changed") }
            }
        """)
        fixture.fail("katalystNative", "generation entry")
    }
}
