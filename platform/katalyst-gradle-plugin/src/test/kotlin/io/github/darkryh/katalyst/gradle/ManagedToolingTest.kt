package io.github.darkryh.katalyst.gradle

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse

class ManagedToolingTest {
    @Test
    fun `automatic alignment reaches application test and library classpaths and can be disabled`() {
        for ((plugin, bucket) in listOf("katalyst" to "implementation", "katalyst.library" to "api")) {
            val fixture = Fixture.create("alignment").apply {
                write("settings.gradle.kts", Sources.SETTINGS)
            }
            fun script(extra: String) = """
                plugins { id("io.github.darkryh.$plugin") }
                $extra
                val platform = configurations.getByName("$bucket").dependencies.filter { it.name == "katalyst-bom" }
                println("BOM count=" + platform.size)
                check(configurations.getByName("testRuntimeClasspath").allDependencies.toList().containsAll(platform))
                check(!pluginManager.hasPlugin("org.graalvm.buildtools.native"))
            """
            fixture.write("build.gradle.kts", script(""))
            assertContains(fixture.build("help", "-Pkatalyst.manageDependencies=true").output, "BOM count=1")
            fixture.write("build.gradle.kts", script("katalyst { dependencyManagement { enabled.set(false) } }"))
            val output = fixture.build("katalystDoctor", "-Pkatalyst.manageDependencies=true").output
            assertContains(output, "BOM count=0")
            assertContains(output, "Automatic BOM: false")
            assertFalse("Native Build Tools target" in output)
        }
    }

    @Test
    fun `managed native compilation is opt in and keeps the metadata check`() {
        val fixture = Fixture.create("managed-native").apply {
            write("settings.gradle.kts", Sources.SETTINGS)
            write("build.gradle.kts", applicationBuild("""
                katalyst { native { enabled.set(true) } }
                extensions.configure<org.graalvm.buildtools.gradle.dsl.GraalVMExtension> {
                    (this as org.gradle.api.plugins.ExtensionAware).extensions
                        .getByType<org.graalvm.buildtools.gradle.dsl.GraalVMReachabilityMetadataRepositoryExtension>()
                        .enabled.set(false)
                }
            """))
        }
        assertContains(fixture.build("nativeCompile", "--dry-run").output, ":katalystNative SKIPPED")
    }
}
