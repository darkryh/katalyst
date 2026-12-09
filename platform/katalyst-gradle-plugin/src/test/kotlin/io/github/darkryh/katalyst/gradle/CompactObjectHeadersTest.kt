package io.github.darkryh.katalyst.gradle

import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

class CompactObjectHeadersTest {
    @Test
    fun `run and the installed launcher enable compact headers and native access unless the app opts out`() {
        val fixture = Fixture.create("compact-headers")
        val runPort = ServerSocket(0).use { it.localPort }
        fixture.write("settings.gradle.kts", Sources.SETTINGS)
        fixture.write("build.gradle.kts", applicationBuild(extra = """
            application { applicationDefaultJvmArgs = listOf("-Dfixture.default-option=present") }
            tasks.named<JavaExec>("run") {
                environment("FIXTURE_EXIT", "true")
                environment("SERVER_PORT", "$runPort")
            }
        """))
        fixture.write("src/main/kotlin/fixture/app/Main.kt", Sources.APP.replace(
            "engine(CioServer)", """
                val vm = java.lang.management.ManagementFactory.getPlatformMXBean(com.sun.management.HotSpotDiagnosticMXBean::class.java)
                println("COMPACT_HEADERS=" + vm.getVMOption("UseCompactObjectHeaders").value)
                println("DEFAULT_OPTION=" + System.getProperty("fixture.default-option"))
                println("NATIVE_ACCESS=" + ClassLoader.getSystemClassLoader().unnamedModule.isNativeAccessEnabled)
                engine(CioServer)
            """.trimIndent(),
        ))
        fixture.write("src/main/resources/application.yaml", Sources.APPLICATION_YAML)
        val script = fixture.file("build/install/fixture-app/bin/fixture-app")
        val javaHome = checkNotNull(System.getProperty("katalyst.fixture.javaHome"))

        fun assertLaunches(compact: Boolean, nativeAccess: Boolean) {
            val build = fixture.build("run", "installDist", "--configuration-cache")
            val installed = fixture.launch(script.path, environment = mapOf("JAVA_HOME" to javaHome))
            assertEquals(0, installed.exitCode, installed.summary)
            for (log in listOf(build.output, installed.output)) {
                assertContains(log, "COMPACT_HEADERS=$compact")
                assertContains(log, "NATIVE_ACCESS=$nativeAccess")
                assertContains(log, "DEFAULT_OPTION=present")
            }
        }

        assertLaunches(compact = true, nativeAccess = true)
        val build = fixture.file("build.gradle.kts").readText()
        fixture.write("build.gradle.kts", build + "\nkatalyst { compactObjectHeaders.set(false) }")
        assertLaunches(compact = false, nativeAccess = true)
        fixture.write("build.gradle.kts", build + "\nkatalyst { enableNativeAccess.set(false) }")
        assertLaunches(compact = true, nativeAccess = false)
    }
}
