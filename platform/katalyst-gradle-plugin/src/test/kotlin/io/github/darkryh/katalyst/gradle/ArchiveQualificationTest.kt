package io.github.darkryh.katalyst.gradle

import org.gradle.testkit.runner.TaskOutcome
import java.io.File
import java.net.ServerSocket
import java.util.jar.JarFile
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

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
    fun `a shadow archive boots with an external-only profile`() {
        val port = ServerSocket(0).use { it.localPort }
        val fixture = application("shadow-external-profile")
            .write("external/application-local.yaml", """
                ktor:
                  deployment:
                    port: $port
                fixture:
                  value: from-external-profile
            """)
            .write("src/main/kotlin/fixture/app/ExternalConfigProbe.kt", """
                package fixture.app

                import io.github.darkryh.katalyst.ktor.middleware.katalystMiddleware
                import io.ktor.server.application.Application

                fun Application.externalConfigProbe() = katalystMiddleware {
                    println("FIXTURE_EXTERNAL_VALUE=" + environment.config.property("fixture.value").getString())
                }
            """)
        fixture.build("shadowJar")

        val launch = fixture.launch(
            "java", "-jar", fixture.file("build/libs/fixture-app-1.0-all.jar").path,
            environment = mapOf(
                "KATALYST_CONFIG_DIR" to fixture.file("external").path,
                "KATALYST_PROFILE" to "local",
                "SERVER_PORT" to "0",
            ),
        )
        assertEquals(0, launch.exitCode, launch.summary)
        assertContains(launch.output, "Katalyst discovery path: AOT", message = launch.summary)
        assertContains(launch.output, "FIXTURE_EXTERNAL_VALUE=from-external-profile", message = launch.summary)
        assertContains(launch.output, "Responding at http://127.0.0.1:$port", message = launch.summary)
    }

    @Test
    fun `a shadow archive boots with resource directories on either side and no extra JVM flags`() {
        val fixture = application("shadow-resources")
        fixture.write("config/application.yaml", Sources.APPLICATION_YAML)
        fixture.write("resources/extra.txt", "extra resource")
        fixture.build("shadowJar")

        val classpath = listOf("config", "build/libs/fixture-app-1.0-all.jar", "resources")
            .joinToString(File.pathSeparator) { fixture.file(it).path }
        val launch = fixture.launch("java", "-cp", classpath, "fixture.app.MainKt")
        assertEquals(0, launch.exitCode, launch.summary)
        assertContains(launch.output, "FIXTURE_GREETER_CREATED", message = launch.summary)
        assertContains(launch.output, "Katalyst discovery path: AOT")
    }

    @Test
    fun `a shadow archive rejects classpath directories with classes or Katalyst metadata`() {
        val fixture = application("shadow-code")
        fixture.build("shadowJar")
        val archive = fixture.file("build/libs/fixture-app-1.0-all.jar")
        val classPath = "fixture/app/Greeter.class"
        val shadowingClass = fixture.file("extra/$classPath").also { it.parentFile.mkdirs() }
        JarFile(archive).use { jar ->
            jar.getInputStream(jar.getJarEntry(classPath)).use { input ->
                shadowingClass.outputStream().use { input.copyTo(it) }
            }
        }
        fixture.write("metadata/META-INF/katalyst/extra.txt", "unexpected metadata")

        for ((entries, forbidden) in listOf(
            listOf(fixture.file("extra"), archive) to shadowingClass,
            listOf(archive, fixture.file("metadata")) to fixture.file("metadata/META-INF/katalyst"),
        )) {
            val launch = fixture.launch("java", "-cp", entries.joinToString(File.pathSeparator), "fixture.app.MainKt")
            assertNotEquals(0, launch.exitCode, launch.summary)
            assertContains(launch.output, "Fat archive classpath extras must be resource-only directories")
            assertContains(launch.output, forbidden.path)
        }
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
