package io.github.darkryh.katalyst.gradle

import org.gradle.testkit.runner.TaskOutcome
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class AotCacheTest {
    @Test
    fun `training uses linked classes from the qualified install and the script tolerates rejected archives`() {
        val trainingPort = ServerSocket(0).use { it.localPort }
        val fixture = Fixture.create("aot cache with space").apply {
            write("settings.gradle.kts", Sources.SETTINGS)
            write("build.gradle.kts", applicationBuild(extra = """
                katalyst {
                    aotCache {
                        enabled.set(true)
                        trainingEnvironment.put("SERVER_PORT", "$trainingPort")
                        trainingEnvironment.put("FIXTURE_EXIT", "false")
                        trainingJvmArgs.add("-Dfixture.training=1")
                    }
                }
            """))
            write("src/main/kotlin/fixture/app/Main.kt", Sources.APP.replace(
                "engine(CioServer)", """println("USER_OPTION=" + System.getProperty("fixture.user-option"))
                val vm = java.lang.management.ManagementFactory.getPlatformMXBean(com.sun.management.HotSpotDiagnosticMXBean::class.java)
                println("COMPACT_HEADERS=" + vm.getVMOption("UseCompactObjectHeaders").value)
                engine(CioServer)""",
            ))
            write("src/main/resources/application.yaml", Sources.APPLICATION_YAML)
        }

        val install = fixture.file("build/install/fixture-app")
        val installedArchive = install.resolve("aot-cache/app.aot")
        fixture.build("installDist", "--configuration-cache")
        assertFalse(installedArchive.exists())
        val batch = install.resolve("bin/fixture-app.bat").readLines()
        val execute = batch.indexOf(":execute")
        val archiveOptions = batch.indexOfFirst { it.startsWith("if exist") && "app.aot" in it }
        val javaLaunch = batch.indexOfFirst { it.startsWith("endlocal &") && "%KATALYST_AOT_CACHE_OPTS%" in it }
        assertTrue(execute >= 0 && execute < archiveOptions && archiveOptions < javaLaunch)
        assertEquals(TaskOutcome.SUCCESS, fixture.build("trainKatalystAotCache", "--configuration-cache")
            .task(":trainKatalystAotCache")?.outcome)
        assertTrue(installedArchive.length() > 0)
        val trainingLog = fixture.file("build/tmp/trainKatalystAotCache/training.log")
        assertContains(trainingLog.readText(), "Application startup complete")
        assertContains(trainingLog.readText(), "COMPACT_HEADERS=true")
        val keyFile = installedArchive.resolveSibling("app.key")
        val originalKey = keyFile.readText()
        val repeat = fixture.build("trainKatalystAotCache", "--configuration-cache")
        assertEquals(TaskOutcome.UP_TO_DATE, repeat.task(":trainKatalystAotCache")?.outcome)
        assertContains(repeat.output, "Reusing configuration cache")

        fixture.write("build.gradle.kts", fixture.file("build.gradle.kts").readText()
            .replace("-Dfixture.training=1", "-Dfixture.training=2"))
        assertEquals(TaskOutcome.SUCCESS, fixture.build("trainKatalystAotCache", "--configuration-cache")
            .task(":trainKatalystAotCache")?.outcome)
        assertNotEquals(originalKey, keyFile.readText())

        val options = "-Dfixture.user-option=present -Xlog:aot=info"
        val flags = mapOf("JAVA_OPTS" to options, "JAVA_HOME" to checkNotNull(System.getProperty("katalyst.fixture.javaHome")))
        fun boot(from: File = install, javaOptions: String = options): Launch =
            fixture.launch(from.resolve("bin/fixture-app").path, environment = flags + ("JAVA_OPTS" to javaOptions)).also { launch ->
                assertEquals(0, launch.exitCode, message = launch.summary)
                assertContains(launch.output, "Katalyst discovery path: AOT", message = launch.summary)
                assertContains(launch.output, "USER_OPTION=present", message = launch.summary)
            }

        val linkedClasses = "Using AOT-linked classes: true"
        val compactHeaders = boot().output
        assertContains(compactHeaders, linkedClasses)
        assertContains(compactHeaders, "COMPACT_HEADERS=true")
        assertFalse(linkedClasses in boot(javaOptions = "$options -XX:AOTMode=off").output)

        val saved = Files.move(installedArchive.toPath(), fixture.file("saved.aot").toPath())
        val missing = boot().output
        assertFalse(linkedClasses in missing)
        assertFalse("trying to map ${installedArchive.path}" in missing)

        installedArchive.writeText("rejected archive")
        val rejected = boot().output
        assertContains(rejected, "Loading static archive failed")
        assertFalse(linkedClasses in rejected)

        Files.move(saved, installedArchive.toPath(), StandardCopyOption.REPLACE_EXISTING)
        val enabledKey = keyFile.readText()
        fixture.write("build.gradle.kts", fixture.file("build.gradle.kts").readText() +
            "\nkatalyst { compactObjectHeaders.set(false) }")
        assertEquals(TaskOutcome.SUCCESS, fixture.build("trainKatalystAotCache", "--configuration-cache")
            .task(":trainKatalystAotCache")?.outcome)
        assertNotEquals(enabledKey, keyFile.readText())
        assertContains(trainingLog.readText(), "COMPACT_HEADERS=false")
        val ordinaryHeaders = boot().output
        assertContains(ordinaryHeaders, "COMPACT_HEADERS=false")
        assertContains(ordinaryHeaders, linkedClasses)

        val relocated = Files.move(install.toPath(), install.resolveSibling("relocated install").toPath()).toFile()
        assertContains(boot(relocated).output, relocated.resolve("aot-cache/app.aot").path)
    }
}
