package io.github.darkryh.katalyst.gradle

import io.github.darkryh.katalyst.discovery.model.PlanFormat
import org.gradle.testkit.runner.TaskOutcome
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Every `Test` task gets a plan linked from its own effective classpath. */
class TestPlansTest {
    private fun application(name: String, extra: String = "", testScan: String = "fixture.app"): Fixture =
        Fixture.create(name).apply {
            write("settings.gradle.kts", Sources.SETTINGS)
            write("build.gradle.kts", applicationBuild(extra = extra))
            write("src/main/kotlin/fixture/app/Main.kt", Sources.APP)
            write("src/main/resources/application.yaml", Sources.APPLICATION_YAML)
            write("src/test/kotlin/fixture/app/AppTest.kt", Sources.suiteTest("fixture.app", "AppTest", testScan))
        }

    @Test
    fun `a second suite gets its own plan and both suites boot`() {
        val fixture = application("suites", extra = """
            val integration = sourceSets.create("integration") {
                compileClasspath += sourceSets.main.get().output + configurations.testRuntimeClasspath.get()
                runtimeClasspath += output + compileClasspath
            }
            tasks.register<Test>("integrationTest") {
                testClassesDirs = integration.output.classesDirs
                classpath = integration.runtimeClasspath
            }
        """)
        fixture.write("src/integration/kotlin/fixture/itest/ItTest.kt", Sources.suiteTest("fixture.itest", "ItTest", "fixture.app"))
        val result = fixture.build("test", "integrationTest")
        assertEquals(TaskOutcome.SUCCESS, result.task(":katalystAotTest")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":katalystAotIntegrationTest")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":test")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":integrationTest")?.outcome)
        for (suite in listOf("test", "integrationTest")) {
            assertTrue(fixture.file("build/generated/katalyst/aot/$suite/${PlanFormat.RESOURCE}").isFile, suite)
        }
        // The suite plans are separate outputs, and neither carries the production plan.
        assertFalse(fixture.file("build/generated/katalyst/aot/main").resolve(PlanFormat.RESOURCE).readBytes()
            .contentEquals(fixture.file("build/generated/katalyst/aot/test/${PlanFormat.RESOURCE}").readBytes()))
    }

    @Test
    fun `a feature present only on the test classpath contributes its companion to the test plan alone`() {
        val fixture = application("contributors", extra = """
            dependencies { testRuntimeOnly(files(${Runtime.files(Runtime.scheduler)})) }
            tasks.register("printCompanions") {
                doLast {
                    tasks.getByName("test")
                    val main = tasks.getByName("katalystAot") as io.github.darkryh.katalyst.gradle.KatalystAotTask
                    val test = tasks.getByName("katalystAotTest") as io.github.darkryh.katalyst.gradle.KatalystAotTask
                    println("MAIN-COMPANIONS=" + main.contributorCoordinates.get())
                    println("TEST-COMPANIONS=" + test.contributorCoordinates.get())
                }
            }
        """.replace("dependencies { testRuntimeOnly", "dependencies {\n  testRuntimeOnly").let { it })
        val result = fixture.build("printCompanions")
        val main = result.output.lines().first { it.startsWith("MAIN-COMPANIONS=") }
        val test = result.output.lines().first { it.startsWith("TEST-COMPANIONS=") }
        assertFalse("katalyst-scheduler-aot" in main, main)
        assertContains(test, "katalyst-scheduler-aot")
    }

    @Test
    fun `each plan is linked for the toolchain of the task that launches it`() {
        val fixture = application("toolchain", extra = """
            tasks.test { javaLauncher = javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(25) } }
            tasks.register("printToolchains") {
                doLast {
                    tasks.getByName("test")
                    val main = tasks.getByName("katalystAot") as io.github.darkryh.katalyst.gradle.KatalystAotTask
                    val test = tasks.getByName("katalystAotTest") as io.github.darkryh.katalyst.gradle.KatalystAotTask
                    println("TOOLCHAINS=" + main.javaVersion.get() + "/" + test.javaVersion.get() + "/" + main.jdkIdentity.get() + "/" + test.jdkIdentity.get())
                }
            }
        """)
        val line = fixture.build("printToolchains").output.lines().first { it.startsWith("TOOLCHAINS=") }.removePrefix("TOOLCHAINS=")
        val (mainVersion, testVersion, mainJdk, testJdk) = line.split("/", limit = 4)
        assertEquals("25", mainVersion)
        assertEquals("25", testVersion)
        assertTrue(mainJdk.isNotBlank() && mainJdk == testJdk, line)
    }

    @Test
    fun `the coverage override narrows what a test may select`() {
        val narrow = application("coverage", extra = """
            katalyst { testScanPackages = listOf("fixture.app") }
        """, testScan = "fixture.app")
        narrow.write("src/main/kotlin/fixture/other/Other.kt", """
            package fixture.other
            import io.github.darkryh.katalyst.core.component.Component
            class Other : Component
        """)
        assertEquals(TaskOutcome.SUCCESS, narrow.build("test").task(":test")?.outcome)
        val graph = narrow.file("build/katalyst/katalyst-test-graph.json")
        assertContains(graph.readText(), "fixture.app.Greeter")
        assertFalse("fixture.other.Other" in graph.readText(), "the declared coverage leaves fixture.other out")

        // Widening the declaration brings the package into the plan's coverage.
        narrow.write("build.gradle.kts", narrow.file("build.gradle.kts").readText()
            .replace("""listOf("fixture.app")""", """listOf("fixture.app", "fixture.other")"""))
        narrow.write("src/test/kotlin/fixture/app/AppTest.kt", Sources.suiteTest("fixture.app", "AppTest", "fixture.other", "fixture.other.Other"))
        assertEquals(TaskOutcome.SUCCESS, narrow.build("test").task(":test")?.outcome)
        assertContains(graph.readText(), "fixture.other.Other")
    }

    @Test
    fun `a library module gets test plans and no application wiring`() {
        assertLibraryPlans("""`java-library`
            id("io.github.darkryh.katalyst")""")
    }

    @Test
    fun `the library plugin configures Kotlin and test plans without an application`() {
        assertLibraryPlans("""id("io.github.darkryh.katalyst.library")""")
    }

    @Test
    fun `the AOT plugin can be applied directly to an existing JVM build`() {
        val fixture = Fixture.create("direct-aot").apply {
            write("settings.gradle.kts", Sources.SETTINGS)
            write("build.gradle.kts", """
                plugins {
                    `java-library`
                    id("io.github.darkryh.katalyst.aot")
                }
                check(!pluginManager.hasPlugin("org.jetbrains.kotlin.jvm"))
            """)
        }
        assertTrue(fixture.hasTask("katalystAotTest"))
        assertFalse(fixture.hasTask("katalystAot"))
    }

    private fun assertLibraryPlans(plugins: String) {
        val fixture = Fixture.create("library").apply {
            write("settings.gradle.kts", Sources.SETTINGS)
            write("build.gradle.kts", """
                plugins {
                    $plugins
                }
                check(pluginManager.hasPlugin("java-library"))
                check(pluginManager.hasPlugin("org.jetbrains.kotlin.plugin.serialization"))
                check(java.toolchain.languageVersion.get() == JavaLanguageVersion.of(25))
                repositories {
                    mavenCentral()
                    maven { url = uri("${Runtime.companionRepository.absolutePath}") }
                }
                dependencies {
                    api(files(${Runtime.files(Runtime.main)}))
                    testImplementation(files(${Runtime.files(Runtime.testing)}))
                }
                tasks.withType<Test>().configureEach {
                    useJUnitPlatform()
                }
            """)
            write("src/main/kotlin/fixture/app/Greeter.kt", """
                package fixture.app
                import io.github.darkryh.katalyst.core.component.Component
                class Greeter : Component
            """)
            write("src/test/kotlin/fixture/app/AppTest.kt", Sources.suiteTest("fixture.app", "AppTest", "fixture.app"))
        }
        val result = fixture.build("test")
        assertEquals(TaskOutcome.SUCCESS, result.task(":katalystAotTest")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":test")?.outcome)
        assertFalse(fixture.hasTask("katalystAot"), "a library module has no production plan")
        assertFalse(fixture.hasTask("run"), "a library module has no application wiring")
        assertFalse(fixture.file("build/generated/katalyst/aot/main").exists())
    }

    @Test
    fun `a test classpath changed after its plan was attached is rejected`() {
        val fixture = application("late", extra = """
            tasks.test { doFirst { } }
            afterEvaluate { tasks.test { classpath += files("late-extra") } }
        """)
        fixture.file("late-extra").mkdirs()
        // The plugin attaches its plan after evaluation; a later addition is not part of the linked layout.
        fixture.write("build.gradle.kts", fixture.file("build.gradle.kts").readText() + """
            gradle.projectsEvaluated { tasks.test { classpath += files("late-extra") } }
        """)
        val failed = fixture.fail("test")
        assertContains(failed.output, "was changed after its plan was linked")
    }
}
