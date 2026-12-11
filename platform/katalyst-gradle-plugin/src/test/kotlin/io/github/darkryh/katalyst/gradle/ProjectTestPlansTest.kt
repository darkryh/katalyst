package io.github.darkryh.katalyst.gradle

import io.github.darkryh.katalyst.discovery.model.GenerationManifest
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import org.gradle.testkit.runner.TaskOutcome
import java.net.ServerSocket
import java.util.jar.JarFile
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ProjectTestPlansTest {
    @Test
    fun `default test coverage includes project dependencies`() {
        val fixture = Fixture.create("test-project-coverage").includeProjects("core", "feature")
        fixture.project("core", """
            plugins { id("io.github.darkryh.katalyst.library") }
            dependencies { api(files(${Runtime.files(Runtime.main)})) }
        """).write("src/main/kotlin/fixture/core/CoreService.kt", """
            package fixture.core
            import io.github.darkryh.katalyst.core.component.Service
            class CoreService : Service
        """)
        fixture.project("feature", testBuild("core")).write(
            "src/test/kotlin/fixture/feature/FeatureTest.kt",
            Sources.suiteTest("fixture.feature", "FeatureTest", "fixture.core", "fixture.core.CoreService", "fixture.feature"),
        )

        val result = fixture.build(":feature:test", "--configuration-cache")
        assertEquals(TaskOutcome.SUCCESS, result.task(":feature:katalystAotTest")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":feature:test")?.outcome)
        assertContains(fixture.build(":feature:test", "--configuration-cache").output, "Reusing configuration cache.")

        fixture.project("feature", testBuild("core") + """
            katalyst { testScanPackages = listOf("fixture.feature") }
        """)
        val excluded = fixture.fail(":feature:test").output
        assertContains(excluded, "scan packages [fixture.core] are outside test plan coverage [fixture.feature]")
        assertContains(excluded, "Add them to `katalyst { testScanPackages }` in Gradle project ':feature'")
    }

    @Test
    fun `tests can depend on an application project`() {
        val fixture = Fixture.create("test-linked-application").includeProjects("app", "e2e")
        val port = ServerSocket(0).use { it.localPort }
        fixture.project("app", applicationBuild(extra = """
            tasks.run {
                environment("FIXTURE_EXIT", "true")
                environment("SERVER_PORT", "$port")
            }
        """))
            .write("src/main/kotlin/fixture/app/Main.kt", Sources.APP)
            .write("src/main/resources/application.yaml", Sources.APPLICATION_YAML)
            .write("src/test/kotlin/fixture/app/AppTest.kt", Sources.suiteTest("fixture.app", "AppTest", "fixture.app"))
        val runtime = Runtime.files(Runtime.main + Runtime.testing)
        fixture.project("e2e", testBuild("app") + """
            dependencies { runtimeOnly(project(":app")) }
            val productionRuntime = files(configurations.runtimeClasspath)
            tasks.register("assertProductionRuntime") {
                inputs.files(productionRuntime)
                doLast {
                    val names = inputs.files.files.map { it.name }
                    check("app-1.0.jar" in names && "app-1.0-unlinked.jar" !in names) { names }
                }
            }
            testing.suites.register<JvmTestSuite>("integrationTest") {
                useJUnitJupiter()
                dependencies {
                    implementation(project(":app"))
                    implementation(files($runtime))
                }
            }
            val tools = sourceSets.create("tools")
            dependencies {
                add(tools.implementationConfigurationName, project(":app"))
                add(tools.implementationConfigurationName, files($runtime))
            }
            val seed = tasks.register<JavaExec>("seed") {
                classpath = tools.runtimeClasspath
                mainClass = "fixture.e2e.SeedKt"
            }
            katalyst { link(seed) }
        """).write(
            "src/test/kotlin/fixture/e2e/EndToEndTest.kt",
            Sources.suiteTest("fixture.e2e", "EndToEndTest", "fixture.app"),
        ).write(
            "src/integrationTest/kotlin/fixture/e2e/IntegrationTest.kt",
            Sources.suiteTest("fixture.e2e", "IntegrationTest", "fixture.app"),
        ).write("src/tools/kotlin/fixture/e2e/Seed.kt", """
            package fixture.e2e
            import fixture.app.Greeter
            import io.github.darkryh.katalyst.testing.core.katalystTestEnvironment
            fun main() {
                katalystTestEnvironment { scan("fixture.app") }.use { it.get<Greeter>() }
                println("FIXTURE_APP_SEED_BOOTED")
            }
        """)

        val result = fixture.build(
            ":e2e:test", ":e2e:integrationTest", ":e2e:seed", ":e2e:assertProductionRuntime",
            ":app:jar", ":app:test", ":app:run", "--configuration-cache",
        )
        assertEquals(TaskOutcome.SUCCESS, result.task(":app:katalystUnlinkedJar")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":e2e:katalystAotTest")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":e2e:test")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":e2e:integrationTest")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":e2e:seed")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":app:jar")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":app:test")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":app:run")?.outcome)
        assertContains(result.output, "FIXTURE_GREETER_CREATED")
        assertContains(result.output, "FIXTURE_APP_SEED_BOOTED")
        JarFile(fixture.file("app/build/libs/app-1.0-unlinked.jar")).use { jar ->
            assertTrue(jar.getEntry("fixture/app/Greeter.class") != null)
            assertTrue(jar.getEntry("application.yaml") != null)
            assertTrue(jar.entries().asSequence().none { GenerationManifest.reserved(it.name) })
        }
        JarFile(fixture.file("app/build/libs/app-1.0.jar")).use { jar ->
            assertTrue(jar.getEntry(PlanFormat.RESOURCE) != null)
        }
    }

    @Test
    fun `plain Kotlin JVM consumers resolve the linked application jar`() {
        val fixture = Fixture.create("plain-kotlin-consumer").includeProjects("app", "consumer")
        fixture.project("app", applicationBuild(testDependencies = false))
            .write("src/main/kotlin/fixture/app/Main.kt", Sources.APP)
            .write("src/main/resources/application.yaml", Sources.APPLICATION_YAML)
        fixture.project("consumer", """
            import java.util.jar.JarFile

            plugins { id("org.jetbrains.kotlin.jvm") }
            kotlin { jvmToolchain(25) }
            dependencies { implementation(project(":app")) }

            val runtime = files(configurations.runtimeClasspath)
            tasks.register("resolveRuntime") {
                inputs.files(runtime)
                doLast {
                    val resolved = inputs.files.files
                    val appJar = resolved.singleOrNull { it.name == "app-1.0.jar" }
                    check(appJar != null && resolved.none { it.name == "app-1.0-unlinked.jar" }) {
                        "Expected only the linked application JAR in the resolved runtime, got " + resolved.map { it.name }
                    }
                    JarFile(appJar).use { jar ->
                        check(jar.getEntry("${PlanFormat.RESOURCE}") != null) { "Missing boot plan in " + appJar.name }
                    }
                }
            }
        """)

        val result = fixture.build(":consumer:resolveRuntime", "--configuration-cache")
        assertEquals(TaskOutcome.SUCCESS, result.task(":app:katalystAot")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":consumer:resolveRuntime")?.outcome)
    }

    @Test
    fun `an opted-in JavaExec covers project dependencies on its test classpath`() {
        val fixture = Fixture.create("seed").includeProjects("core", "feature")
        fixture.project("core", """
            plugins { id("io.github.darkryh.katalyst.library") }
            dependencies { api(files(${Runtime.files(Runtime.main)})) }
        """).write("src/main/kotlin/fixture/core/CoreComponent.kt", """
            package fixture.core
            import io.github.darkryh.katalyst.core.component.Component
            class CoreComponent : Component
        """)
        fixture.project("feature", """
            plugins { id("io.github.darkryh.katalyst.library") }
            dependencies {
                implementation(project(":core"))
                testImplementation(files(${Runtime.files(Runtime.testing)}))
            }
            tasks.register<JavaExec>("seed") {
                classpath = sourceSets.test.get().runtimeClasspath
                mainClass = "fixture.feature.SeedKt"
            }
            tasks.test {
                useJUnitPlatform()
                classpath += files("seed-config")
            }
            val seedWithConfig = tasks.register<JavaExec>("seedWithConfig") {
                classpath = sourceSets.test.get().runtimeClasspath + files("seed-config")
                mainClass = "fixture.feature.SeedKt"
                args("--expect-seed-config")
            }
            katalyst {
                link(tasks.named<JavaExec>("seed"))
                link(seedWithConfig)
            }
            gradle.projectsEvaluated {
                seedWithConfig.configure { classpath += files("late-config") }
            }
        """).write("src/test/kotlin/fixture/feature/Seed.kt", """
            package fixture.feature
            import fixture.core.CoreComponent
            import io.github.darkryh.katalyst.core.component.Component
            import io.github.darkryh.katalyst.testing.core.katalystTestEnvironment
            import kotlin.test.Test
            class SeedComponent : Component

            private fun checkSeedConfig() {
                val resource = Thread.currentThread().contextClassLoader.getResource("seed.properties")
                check(resource?.readText()?.trim() == "fixture=true")
            }

            fun main(args: Array<String>) {
                if ("--expect-seed-config" in args) {
                    checkSeedConfig()
                    val resource = Thread.currentThread().contextClassLoader.getResource("late.properties")
                    check(resource?.readText()?.trim() == "late=true")
                }
                katalystTestEnvironment { scan("fixture.core", "fixture.feature") }.use {
                    it.get<CoreComponent>()
                    it.get<SeedComponent>()
                    println("FIXTURE_SEED_BOOTED")
                }
            }

            class SeedResourceTest {
                @Test
                fun bootsWithResources() {
                    checkSeedConfig()
                    katalystTestEnvironment { scan("fixture.core", "fixture.feature") }.use { it.get<CoreComponent>() }
                }
            }
        """).write("seed-config/seed.properties", "fixture=true")
            .write("late-config/late.properties", "late=true")

        val arguments = arrayOf(":feature:seed", ":feature:seedWithConfig", ":feature:test", "--configuration-cache")
        val result = fixture.build(*arguments)
        assertEquals(TaskOutcome.SUCCESS, result.task(":feature:katalystAotExecSeed")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":feature:seed")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":feature:seedWithConfig")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":feature:test")?.outcome)
        assertEquals(2, result.output.lineSequence().count { it == "FIXTURE_SEED_BOOTED" })
        val cached = fixture.build(*arguments)
        assertContains(cached.output, "Reusing configuration cache.")
        assertEquals(2, cached.output.lineSequence().count { it == "FIXTURE_SEED_BOOTED" })

        val extraClass = fixture.file("feature/late-config/Unexpected.class").apply { writeText("class bytes") }
        val failed = fixture.fail(":feature:seedWithConfig")
        assertContains(failed.output, "differs from the layout the plan was linked against")
        assertContains(failed.output, extraClass.path)
    }

    private fun testBuild(dependency: String): String = """
        plugins {
            `java-library`
            id("io.github.darkryh.katalyst.aot")
        }
        apply(plugin = "org.jetbrains.kotlin.jvm")
        java { toolchain.languageVersion = JavaLanguageVersion.of(25) }
        dependencies {
            testImplementation(project(":$dependency"))
            testImplementation(files(${Runtime.files(Runtime.main)}, ${Runtime.files(Runtime.testing)}))
        }
        tasks.test {
            useJUnitPlatform()
            testLogging {
                exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
                events("failed")
            }
        }
    """
}
