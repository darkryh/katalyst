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
            repositories { mavenCentral() }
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
        """).write(
            "src/test/kotlin/fixture/e2e/EndToEndTest.kt",
            Sources.suiteTest("fixture.e2e", "EndToEndTest", "fixture.app"),
        ).write(
            "src/integrationTest/kotlin/fixture/e2e/IntegrationTest.kt",
            Sources.suiteTest("fixture.e2e", "IntegrationTest", "fixture.app"),
        )

        val result = fixture.build(
            ":e2e:test", ":e2e:integrationTest", ":e2e:assertProductionRuntime",
            ":app:jar", ":app:test", ":app:run", "--configuration-cache",
        )
        assertEquals(TaskOutcome.SUCCESS, result.task(":app:katalystUnlinkedJar")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":e2e:katalystAotTest")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":e2e:test")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":e2e:integrationTest")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":app:jar")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":app:test")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":app:run")?.outcome)
        assertContains(result.output, "FIXTURE_GREETER_CREATED")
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
            repositories { mavenCentral() }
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
    fun `an opted-in JavaExec boots from its test classpath in library mode`() {
        val fixture = Fixture.create("seed").includeProjects("tools")
        fixture.project("tools", """
            plugins { id("io.github.darkryh.katalyst.library") }
            repositories { mavenCentral() }
            dependencies { testImplementation(files(${Runtime.files(Runtime.testing)})) }
            val seed by tasks.registering(JavaExec::class) {
                classpath = sourceSets.test.get().runtimeClasspath
                mainClass = "fixture.seed.SeedKt"
            }
            katalyst { link(tasks.named<JavaExec>("seed")) }
        """).write("src/test/kotlin/fixture/seed/Seed.kt", """
            package fixture.seed
            import io.github.darkryh.katalyst.core.component.Component
            import io.github.darkryh.katalyst.testing.core.katalystTestEnvironment
            class SeedComponent : Component
            fun main() {
                katalystTestEnvironment { scan("fixture.seed") }.use {
                    it.get<SeedComponent>()
                    println("FIXTURE_SEED_BOOTED")
                }
            }
        """)

        val result = fixture.build(":tools:seed", "--configuration-cache")
        assertEquals(TaskOutcome.SUCCESS, result.task(":tools:katalystAotExecSeed")?.outcome)
        assertContains(result.output, "FIXTURE_SEED_BOOTED")
        assertContains(fixture.build(":tools:seed", "--configuration-cache").output, "Reusing configuration cache.")
    }

    private fun testBuild(dependency: String): String = """
        plugins {
            `java-library`
            id("io.github.darkryh.katalyst.aot")
        }
        apply(plugin = "org.jetbrains.kotlin.jvm")
        java { toolchain.languageVersion = JavaLanguageVersion.of(25) }
        repositories { mavenCentral() }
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
