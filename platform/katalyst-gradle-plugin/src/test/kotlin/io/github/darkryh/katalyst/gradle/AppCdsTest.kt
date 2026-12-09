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

class AppCdsTest {
    @Test
    fun `training shares classes from the qualified install and the script tolerates rejected archives`() {
        val trainingPort = ServerSocket(0).use { it.localPort }
        val fixture = Fixture.create("cds with space").apply {
            write("settings.gradle.kts", Sources.SETTINGS)
            write("build.gradle.kts", applicationBuild(extra = """
                katalyst {
                    appCds {
                        enabled.set(true)
                        trainingEnvironment.put("SERVER_PORT", "$trainingPort")
                        trainingEnvironment.put("FIXTURE_EXIT", "false")
                        trainingJvmArgs.add("-Dfixture.training=1")
                    }
                }
            """))
            write("src/main/kotlin/fixture/app/Main.kt", Sources.APP.replace(
                "engine(CioServer)", """println("USER_OPTION=" + System.getProperty("fixture.user-option"))
                engine(CioServer)""",
            ))
            write("src/main/resources/application.yaml", Sources.APPLICATION_YAML)
        }

        val install = fixture.file("build/install/fixture-app")
        val installedArchive = install.resolve("app-cds/application.jsa")
        fixture.build("installDist", "--configuration-cache")
        assertFalse(installedArchive.exists())
        val batch = install.resolve("bin/fixture-app.bat").readLines()
        val execute = batch.indexOf(":execute")
        val archiveOptions = batch.indexOfFirst { it.startsWith("if exist") && "application.jsa" in it }
        val javaLaunch = batch.indexOfFirst { it.startsWith("endlocal &") && "%KATALYST_CDS_OPTS%" in it }
        assertTrue(execute >= 0 && execute < archiveOptions && archiveOptions < javaLaunch)
        assertEquals(TaskOutcome.SUCCESS, fixture.build("trainKatalystAppCds", "--configuration-cache")
            .task(":trainKatalystAppCds")?.outcome)
        assertTrue(installedArchive.length() > 0)
        val keyFile = installedArchive.resolveSibling("application.key")
        val originalKey = keyFile.readText()
        val repeat = fixture.build("trainKatalystAppCds", "--configuration-cache")
        assertEquals(TaskOutcome.UP_TO_DATE, repeat.task(":trainKatalystAppCds")?.outcome)
        assertContains(repeat.output, "Reusing configuration cache")

        fixture.write("build.gradle.kts", fixture.file("build.gradle.kts").readText()
            .replace("-Dfixture.training=1", "-Dfixture.training=2"))
        assertEquals(TaskOutcome.SUCCESS, fixture.build("trainKatalystAppCds", "--configuration-cache")
            .task(":trainKatalystAppCds")?.outcome)
        assertNotEquals(originalKey, keyFile.readText())

        val options = "-Dfixture.user-option=present -Xlog:cds=info,class+load=info"
        val flags = mapOf("JAVA_OPTS" to options, "JAVA_HOME" to checkNotNull(System.getProperty("katalyst.fixture.javaHome")))
        fun boot(from: File = install, javaOptions: String = options): Launch =
            fixture.launch(from.resolve("bin/fixture-app").path, environment = flags + ("JAVA_OPTS" to javaOptions)).also { launch ->
                assertEquals(0, launch.exitCode, message = launch.summary)
                assertContains(launch.output, "Katalyst discovery path: AOT", message = launch.summary)
                assertContains(launch.output, "USER_OPTION=present", message = launch.summary)
            }

        val sharedClass = "fixture.app.MainKt source: shared objects file (top)"
        assertContains(boot().output, sharedClass)
        assertFalse(sharedClass in boot(javaOptions = "$options -Xshare:off").output)

        val saved = Files.move(installedArchive.toPath(), fixture.file("saved.jsa").toPath())
        val missing = boot().output
        assertFalse(sharedClass in missing)
        assertFalse("trying to map ${installedArchive.path}" in missing)

        installedArchive.writeText("rejected archive")
        val rejected = boot().output
        assertContains(rejected, "Unable to use shared archive")
        assertFalse(sharedClass in rejected)

        Files.move(saved, installedArchive.toPath(), StandardCopyOption.REPLACE_EXISTING)
        val relocated = Files.move(install.toPath(), install.resolveSibling("relocated install").toPath()).toFile()
        assertContains(boot(relocated).output, relocated.resolve("app-cds/application.jsa").path)
    }
}
