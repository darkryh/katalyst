package io.github.darkryh.katalyst.gradle

import org.gradle.testkit.runner.TaskOutcome
import java.nio.file.Files
import kotlin.test.*

class NativeRulesTest {
    private val report = "build/reports/katalyst/native-reflection.txt"
    private val metadata = "build/generated/katalyst/native/META-INF/native-image/fixture/fixture-app/reachability-metadata.json"

    private fun app() = Fixture.create("reflection", Files.createTempDirectory("rules-cache").toFile()).apply {
        withNativePlugin = true
        write("settings.gradle.kts", Sources.SETTINGS)
        write("src/main/kotlin/fixture/app/Main.kt", Sources.APP)
        write("src/main/resources/application.yaml", Sources.APPLICATION_YAML)
        write("src/main/kotlin/dto/Models.kt", """
            package dto
            data class Order(val rows: List<Row>)
            data class Row(var count: Int)
        """)
    }

    private fun Fixture.script(extra: String) = write("build.gradle.kts", applicationBuild(
        pluginExtra = """id("org.graalvm.buildtools.native")""",
        extra = "graalvmNative.metadataRepository.enabled.set(false)\n$extra",
    ))

    @Test
    fun versionedInputsAndRelocation() {
        val f = app()
        val script = """
            val root = providers.gradleProperty("root").orElse("dto.Order")
            katalyst {
                native { reflection { models(classes(root)) { fields() } } }
                native { reflection { constructors(classes("dto.Row")) } }
            }
        """
        f.script(script)
        val args = arrayOf("katalystNative", "--configuration-cache")
        f.build(*args)
        val result = f.build(*args)
        assertContains(result.output, "Reusing configuration cache")
        assertEquals(TaskOutcome.UP_TO_DATE, result.task(":katalystNative")?.outcome)
        val original = f.file(report).readText()
        assertContains(original, "field count")
        assertContains(original, "constructors(")
        assertContains(f.file(metadata).readText(), "dto.Order")
        val copy = f.relocated("reflection")
        assertEquals(TaskOutcome.FROM_CACHE, copy.build(*args).task(":katalystNative")?.outcome)
        assertEquals(original, copy.file(report).readText())
        f.fail("nativeCompile -x katalystNative -Proot=dto.Row", "Stale Katalyst native stamp")
        val changed = f.build(*args, "-Proot=dto.Row")
        assertEquals(TaskOutcome.SUCCESS, changed.task(":katalystNative")?.outcome)
        assertFalse("dto.Order" in f.file(report).readText())
        f.fail("katalystNative -Proot=other.Order", "No matches for models(classes(\"other.Order\"))", "dto.Order")
    }

    @Test
    fun receiverAndAnnotationCrossProjectAndJarBoundaries() {
        val f = app().includeProjects("base", "child")
        f.project("base", "plugins { `java-library` }").write("src/main/java/api/Plugin.java", """
            package api;
            public interface Plugin {
                @Deprecated default String greet(String name) { return name; }
            }
        """)
        f.project("child", "plugins { `java-library` }\ndependencies { api(project(\":base\")) }")
            .write("src/main/java/impl/Child.java", "package impl; public class Child implements api.Plugin {}")
        val declarations = listOf(
            """callable(functionsAnnotatedWith("java.lang.Deprecated", on = subtypesOf("api.Plugin")), publicFunctionsOf(classes("impl.Child")))""",
            """models(packages("dto"))""",
            """constructors(classes("io.ktor.http.ContentType"))""",
            """fields(fieldsNamed("parameters", "content", on = classes("io.ktor.http.HeaderValueWithParameters")))""",
            """callable(functionsNamed("match", on = classes("io.ktor.http.ContentType")))""",
        )
        fun configure(rules: List<String>) = f.script("""
            dependencies { implementation(project(":child")) }
            katalyst { native { reflection {
                ${rules.joinToString("\n")}
            } } }
        """)
        configure(declarations)
        f.build("katalystNative")
        val text = f.file(report).readText()
        for (s in listOf("impl.Child", "api.Plugin", "greet(java.lang.String)", "setCount(int)", "io.ktor.http.ContentType", "field parameters", "field content", "match(")) {
            assertContains(text, s)
        }
        configure(declarations.reversed())
        assertEquals(TaskOutcome.UP_TO_DATE, f.build("katalystNative").task(":katalystNative")?.outcome)
    }

    @Test
    fun groovyActions() {
        val f = app()
        f.write("build.gradle", """
            plugins {
                id 'io.github.darkryh.katalyst'
                id 'org.graalvm.buildtools.native'
            }
            group = 'fixture'
            version = '1.0'
            application { mainClass = 'fixture.app.MainKt' }
            dependencies { implementation files(${Runtime.files(Runtime.main)}) }
            katalyst {
                delegate.native {
                    reflection {
                        models(classes('dto.Order')) { fields() }
                        fields(fieldsNamed('rows', classes('dto.Order')))
                        callable(functionsNamed('getRows', classes('dto.Order')))
                        callable(functionsNamed(['getCount', 'setCount'] as String[], classes('dto.Row')))
                    }
                }
            }
        """)
        f.build("katalystNative")
        assertContains(f.file(report).readText(), "setCount(int)")
        assertContains(f.file(report).readText(), "field count")
    }

    @Test
    fun absentPluginDoesNotRealiseRules() {
        val f = app()
        f.withNativePlugin = false
        f.write("build.gradle.kts", applicationBuild("""
            val missing = providers.provider<String> { error("unexpected resolution") }
            katalyst { native { reflection { models(classes(missing)) } } }
        """))
        assertFalse(f.hasTask("katalystNative"))
        f.build("jar")
        assertFalse(f.file(report).exists())
    }
}
