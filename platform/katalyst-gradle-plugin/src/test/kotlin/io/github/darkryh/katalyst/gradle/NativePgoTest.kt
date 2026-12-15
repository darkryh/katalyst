package io.github.darkryh.katalyst.gradle

import org.gradle.testkit.runner.TaskOutcome
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class NativePgoTest {
    private fun app(block: String) = Fixture.create("pgo").apply {
        write("settings.gradle.kts", Sources.SETTINGS)
        write("build.gradle.kts", applicationBuild(
            pluginExtra = """id("org.graalvm.buildtools.native")""",
            extra = """
                graalvmNative.metadataRepository.enabled.set(false)
                katalyst { native { pgo { $block } } }
            """,
        ))
        write("src/main/kotlin/fixture/app/Main.kt", Sources.APP)
        write("src/main/resources/application.yaml", Sources.APPLICATION_YAML)
    }

    @Test
    fun `training and verification are explicit and never change nativeCompile`() {
        val fixture = app("""
            garbageCollector.set(io.github.darkryh.katalyst.gradle.NativeGarbageCollector.G1)
            training {
                readinessUrl.set("http://127.0.0.1:8192/ready")
                command.set(listOf("trainer", "argument with spaces"))
            }
            verification {
                readinessUrl.set("http://127.0.0.1:8192/ready")
                latency {
                    path.set("/health")
                    requestsPerSecond.set(20)
                    maxP99Millis.set(100)
                }
            }
        """)
        val plain = fixture.build("nativeCompile", "--dry-run").output
        assertFalse("nativeTrain" in plain)
        assertFalse("nativeOptimizedCompile" in plain)
        val graph = fixture.build("nativeVerify", "--dry-run").output
        for (task in listOf("katalystNative", "nativeInstrumentedCompile", "nativeTrain", "nativeOptimizedCompile", "nativeVerify")) {
            assertContains(graph, ":$task SKIPPED")
        }
    }

    @Test
    fun `imported profiles are validated without launching training`() {
        val fixture = app("""profiles.from("traffic.iprof")""")
        fixture.write("traffic.iprof", "{}")
        fixture.fail("nativeProfiles", "traffic.iprof")
        fixture.write("traffic.iprof", """{"version":"1.0.0","types":[{"id":0,"name":"Test"}],"methods":[{"id":1,"name":"run","signature":[0,0]}],"callCountProfiles":[{"ctx":"1:0","records":[1]}]}""")
        val args = arrayOf("nativeProfiles", "--configuration-cache")
        fixture.build(*args)
        val result = fixture.build(*args)
        assertContains(result.output, "Reusing configuration cache")
        assertEquals(TaskOutcome.UP_TO_DATE, result.task(":nativeProfiles")?.outcome)
        assertFalse("nativeTrain" in fixture.build("nativeOptimizedCompile", "--dry-run").output)
    }
}
