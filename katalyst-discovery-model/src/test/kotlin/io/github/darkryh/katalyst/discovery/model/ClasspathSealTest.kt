package io.github.darkryh.katalyst.discovery.model

import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.jar.JarOutputStream
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ClasspathSealTest {
    @TempDir
    lateinit var root: File

    @Test
    fun `mismatch names the linked and actual paths with nearby entries`() {
        val app = classes("application")
        val jar = root.resolve("fixture.jar").apply { JarOutputStream(outputStream()).close() }
        val linked = (1..9).map { classes("core/build/classes/kotlin/dependency-$it") } + jar
        val replacement = classes("launch/replacement")
        val actual = linked.toMutableList().apply { this[4] = replacement }
        val seal = ClasspathSeal.compute(listOf(app), linked, 25)

        val labels = (1..9).map { "build/classes/kotlin/dependency-$it" } + "fixture.jar"
        assertEquals(labels, seal.dependencyLabels)
        assertTrue(seal.dependencyLabels.none { File(it).isAbsolute })
        assertTrue(seal.matches(seal.copy(dependencyLabels = emptyList())))
        val message = assertFailsWith<IllegalStateException> {
            seal.verify(listOf(app) + actual, app, 25)
        }.message.orEmpty()
        assertContains(message, "at dependency 5")
        assertContains(message, "> 5. expected ${labels[4]} | actual ${replacement.canonicalPath}")
        assertContains(message, "2. expected ${labels[1]}")
        assertContains(message, "8. expected ${labels[7]}")
        assertEquals(8, message.lines().size)
    }

    @Test
    fun `mismatch identifies missing and appended entries`() {
        val app = classes("application")
        val dependency = classes("core/build/classes/kotlin/main")
        val seal = ClasspathSeal.compute(listOf(app), listOf(dependency), 25)
        val missing = assertFailsWith<IllegalStateException> {
            seal.verify(listOf(app), app, 25)
        }.message.orEmpty()
        assertContains(missing, "expected build/classes/kotlin/main | actual <missing entry>")

        val extra = classes("extra")
        val added = assertFailsWith<IllegalStateException> {
            seal.verify(listOf(app, dependency, extra), app, 25)
        }.message.orEmpty()
        assertContains(added, "expected <added entry> | actual ${extra.canonicalPath}")
    }

    @Test
    fun `resource directories are ignored until they contain classes`() {
        val plan = root.resolve("plan").apply { mkdir() }
        val app = classes("application")
        val appResources = root.resolve("app-resources").apply { mkdir() }
        val dependencyResources = root.resolve("dependency-resources").apply {
            mkdir()
            resolve("fixture.properties").writeText("fixture=true")
        }
        val dependency = classes("dependency")
        val seal = ClasspathSeal.compute(listOf(app, appResources), listOf(dependencyResources, dependency), 25)
        val launch = listOf(plan, app, appResources, dependencyResources, dependency)

        seal.verify(launch, plan, 25)

        dependencyResources.resolve("Added.class").writeText("added code")
        val message = assertFailsWith<IllegalStateException> { seal.verify(launch, plan, 25) }.message.orEmpty()
        assertContains(message, "> 1. expected ${seal.dependencyLabels.last()} | actual ${dependencyResources.canonicalPath}")
    }

    private fun classes(path: String): File = root.resolve(path).apply {
        mkdirs()
        resolve("Example.class").writeText(path)
    }
}
