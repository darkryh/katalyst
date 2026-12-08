package io.github.darkryh.katalyst.aotchecks

import io.github.darkryh.katalyst.aot.KatalystAotCompiler
import io.github.darkryh.katalyst.discovery.model.DiscoveryRules
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import org.junit.jupiter.api.io.TempDir
import java.io.DataInputStream
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ProductionRootsTest {
    @TempDir
    lateinit var work: File

    private val fixtures = "io.github.darkryh.katalyst.aotchecks.launch"
    private val classes = File(javaClass.protectionDomain.codeSource.location.toURI())
    private val jars = System.getProperty("java.class.path").split(File.pathSeparator)
        .map(::File).filter { it.isFile && it.extension == "jar" }

    private fun generate(main: String, declared: List<String>? = null): File = work.resolve(main).also { output ->
        KatalystAotCompiler.generate(
            listOf(classes), jars, Runtime.version().feature(), output, work.resolve("$main.json"),
            rootsOverride = declared, mainClass = "$fixtures.$main",
        )
    }

    private fun plan(main: String, declared: List<String>? = null) =
        generate(main, declared).resolve(PlanFormat.RESOURCE).inputStream()
            .use { PlanFormat.read(DataInputStream(it)) }

    @Test
    fun `only the selected main contributes roots and its final call wins`() {
        val first = plan("LastLiteral", listOf("example.second", "example.first"))
        assertEquals(listOf("example.first", "example.second"), first.roots)
        assertEquals("$fixtures.LastLiteral", first.mainClass)
        assertTrue(first.components.isEmpty())
        assertEquals(listOf("other.app"), plan("OtherMain").roots)
        assertEquals(listOf("noarg.app"), plan("LaunchFixturesKt").roots)
    }

    @Test
    fun `conditional calls are inferred when every successful exit has the same final roots`() {
        assertEquals(listOf("last.app"), plan("OverwrittenConditional").roots)
        assertEquals(listOf("same.app", "shared.app"), plan("SameAcrossBranches").roots)
    }

    @Test
    fun `opaque roots require a declaration naming the selected main`() {
        for (main in listOf("Spread", "Conditional", "Helper")) {
            val failure = assertFailsWith<IllegalArgumentException> { plan(main) }
            assertContains(failure.message.orEmpty(), "$fixtures.$main.main")
            assertContains(failure.message.orEmpty(), DiscoveryRules.ROOTS_DECLARATION)
            assertEquals(listOf("declared.app"), plan(main, listOf("declared.app")).roots)
        }
    }

    @Test
    fun `a declaration cannot contradict the proven final roots`() {
        val failure = assertFailsWith<IllegalArgumentException> { plan("OtherMain", listOf("example.app")) }
        assertContains(failure.message.orEmpty(), "proves scanPackages [other.app] but Gradle declares [example.app]")
        assertContains(failure.message.orEmpty(), DiscoveryRules.ROOTS_DECLARATION)
    }

    @Test
    fun `omitted empty and explicitly empty roots fail the production build`() {
        for ((main, declared) in listOf("Omitted" to null, "Empty" to null, "Spread" to emptyList<String>(),
            "Omitted" to listOf("declared.app"))) {
            val failure = assertFailsWith<IllegalArgumentException> { plan(main, declared) }
            assertContains(failure.message.orEmpty(), DiscoveryRules.EMPTY_ROOTS)
        }
    }

    @Test
    fun `invalid package names fail in literal and declared roots`() {
        assertContains(assertFailsWith<IllegalArgumentException> { plan("Malformed") }.message.orEmpty(), "broken..app")
        for (name in listOf("", " ", "a/b", "a.b.", "a.1b", " a.b", "a-b")) {
            val failure = assertFailsWith<IllegalArgumentException> { plan("Spread", listOf(name)) }
            assertContains(failure.message.orEmpty(), "Invalid scanPackages root '$name'")
        }
    }

    @Test
    fun `a production boot rejects different or empty roots before DI even without strict mode`() {
        val output = generate("BootProbe", listOf("example", "example.app"))
        fun boot(vararg roots: String, main: String = "BootProbe"): String {
            val classpath = (listOf(classes, output) + jars).joinToString(File.pathSeparator)
            val process = ProcessBuilder(
                File(System.getProperty("java.home"), "bin/java").path,
                "-Dkatalyst.aot.strict=false", "-cp", classpath, "$fixtures.$main", *roots,
            ).redirectErrorStream(true).start()
            val log = process.inputStream.bufferedReader().use { it.readText() }
            assertEquals(1, process.waitFor(), log)
            return log
        }
        val narrow = boot("example.app")
        assertContains(narrow, "$fixtures.BootProbe.main")
        assertContains(narrow, "Expected [example, example.app], actual [example.app]")
        assertContains(narrow, DiscoveryRules.ROOTS_DECLARATION)
        assertContains(boot(), DiscoveryRules.EMPTY_ROOTS)
        assertContains(boot("a..b"), "Invalid scanPackages root 'a..b'")
        val matched = boot("example.app", "example", "example.app")
        assertContains(matched, "Katalyst discovery path: AOT")
        assertContains(matched, "No Katalyst bean engine was selected")
        val other = boot("example", "example.app", main = "OtherBootProbe")
        assertContains(other, "plan for $fixtures.BootProbe.main cannot launch $fixtures.OtherBootProbe.main")
    }
}
