package io.github.darkryh.katalyst.aot

import io.github.darkryh.katalyst.discovery.model.DiscoveryRules
import io.github.darkryh.katalyst.discovery.model.PlanData
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import io.github.darkryh.katalyst.discovery.model.PlanRelink
import io.github.darkryh.katalyst.discovery.model.ViewIndex
import org.junit.jupiter.api.io.TempDir
import java.io.DataInputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A plan re-linked from its view index for narrower scan packages must equal the plan linked for them directly. */
class PlanRelinkTest {
    @TempDir
    lateinit var work: File

    private val base = "io.github.darkryh.katalyst.aot.relink"
    private fun classes(): File = File(javaClass.protectionDomain.codeSource.location.toURI())
    private fun jars(): List<File> = System.getProperty("java.class.path").split(File.pathSeparator)
        .map(::File).filter { it.isFile && it.extension == "jar" }

    private fun generate(name: String, application: List<File>, dependencies: List<File>, roots: List<String>): File {
        val output = work.resolve(name)
        KatalystAotCompiler.generate(application, dependencies, Runtime.version().feature(), output,
            work.resolve("$name.json"), rootsOverride = roots)
        return output
    }

    private fun plan(output: File) = output.resolve(PlanFormat.RESOURCE).inputStream().buffered()
        .use { PlanFormat.read(DataInputStream(it)) }

    private fun index(output: File) = output.resolve(ViewIndex.RESOURCE).inputStream().buffered()
        .use { ViewIndex.read(DataInputStream(it)) }

    /** Everything observable from the plan except indexes into the generated call-site tables. */
    private fun shape(plan: PlanData) = listOf(
        plan.roots, plan.categories, plan.order, plan.tables, plan.configs,
        plan.components.map { it.copy(factory = 0, fallback = it.fallback) },
        plan.routes.map { it.copy(installer = 0) },
    )

    private fun check(application: List<File>, dependencies: List<File>, full: List<String>, narrower: List<List<String>>) {
        val wide = generate("wide", application, dependencies, full)
        val widePlan = plan(wide)
        val index = index(wide)
        for ((position, roots) in narrower.withIndex()) {
            val direct = plan(generate("direct$position", application, dependencies, roots))
            val relinked = PlanRelink.relink(widePlan, index, DiscoveryRules.roots(roots))
            assertEquals(shape(direct), shape(relinked), "re-link for $roots")
            if (roots.size == 1 && roots.single() == base) assertTrue(relinked.components.isNotEmpty())
        }
    }

    @Test
    fun `re-linking for narrower packages equals linking for them`() {
        check(listOf(classes()), jars(), listOf(base), listOf(
            listOf(base), listOf("$base.one"), listOf("$base.two"), listOf("$base.two.deep"),
            listOf("$base.one", "$base.two.deep"), listOf("$base.two", "$base.one"),
        ))
    }

    @Test
    fun `the index round-trips`() {
        val index = index(generate("roundtrip", listOf(classes()), jars(), listOf(base)))
        assertTrue(index.classes.any { it.name == "$base.one.OneService" })
        assertTrue(index.facts.containsKey("$base.RelinkBase"))
        assertEquals(listOf(base), index.roots)
    }

    @Test
    fun `coverage is by sub-package only`() {
        assertTrue(PlanRelink.covers(listOf("a.b"), listOf("a.b")))
        assertTrue(PlanRelink.covers(listOf("a.b"), listOf("a.b.c", "a.b.d.e")))
        assertFalse(PlanRelink.covers(listOf("a.b"), listOf("a")))
        assertFalse(PlanRelink.covers(listOf("a.b"), listOf("a.bc")))
        assertFalse(PlanRelink.covers(listOf("a.b"), listOf("a.b", "x")))
        assertFalse(PlanRelink.covers(listOf("a.b"), emptyList()))
    }

    @Test
    fun `a dependency jar without a package directory entry is not scanned for that package`() {
        val source = classes().resolve(base.replace('.', '/'))
        val jar = work.resolve("lib.jar")
        ZipOutputStream(jar.outputStream()).use { zip ->
            // Explicit directory entries only for the root and `one`: `two` and `two/deep` have none.
            for (directory in listOf("${base.replace('.', '/')}/", "${base.replace('.', '/')}/one/")) {
                zip.putNextEntry(ZipEntry(directory)); zip.closeEntry()
            }
            source.walkTopDown().filter { it.isFile }.sorted().forEach { file ->
                zip.putNextEntry(ZipEntry(base.replace('.', '/') + "/" + file.relativeTo(source).invariantSeparatorsPath))
                zip.write(file.readBytes())
                zip.closeEntry()
            }
        }
        val application = work.resolve("empty-app").apply { mkdirs() }
        // The SPI classes come from the runtime jars; the fixture classes only from `lib.jar`.
        check(listOf(application), jars() + jar, listOf(base), listOf(listOf(base), listOf("$base.one"), listOf("$base.two")))
        val wide = plan(generate("jar-wide", listOf(application), jars() + jar, listOf(base)))
        assertTrue(wide.components.any { it.name == "$base.two.TwoService" })
        val two = plan(generate("jar-two", listOf(application), jars() + jar, listOf("$base.two")))
        assertTrue(two.components.isEmpty(), "the jar has no directory entry for the package, so package scanning cannot see it")
    }
}
