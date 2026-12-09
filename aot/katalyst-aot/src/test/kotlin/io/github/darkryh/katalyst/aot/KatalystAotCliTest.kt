package io.github.darkryh.katalyst.aot

import io.github.darkryh.katalyst.discovery.model.PlanFormat
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.PrintStream
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The command line links exactly what the compiler API links, deterministically, from nothing but its arguments. */
class KatalystAotCliTest {
    @TempDir
    lateinit var work: File

    private val relink = "io/github/darkryh/katalyst/aot/relink"
    private val base = "io.github.darkryh.katalyst.aot.relink"
    private fun classes() = File(javaClass.protectionDomain.codeSource.location.toURI())
    private fun jars() = System.getProperty("java.class.path").split(File.pathSeparator).map(::File)
        .filter { it.isFile && it.extension == "jar" }

    private class Run(val status: Int, val out: String, val err: String)

    private fun run(vararg args: String): Run {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val status = KatalystAotCli.run(args.toList(), PrintStream(out), PrintStream(err))
        return Run(status, out.toString(), err.toString())
    }

    private fun plan(output: File) = output.resolve(PlanFormat.RESOURCE).inputStream().buffered()
        .use { PlanFormat.read(DataInputStream(it)) }

    private fun tree(directory: File): Map<String, List<Byte>> = directory.walkTopDown().filter(File::isFile)
        .associate { it.relativeTo(directory).invariantSeparatorsPath to it.readBytes().toList() }

    /** A copy of the relink fixtures that holds only the `one` and `two` packages, so the packages can be excluded. */
    private fun fixtureSubset(): File = work.resolve("subset").also { target ->
        for (name in listOf("one", "two")) classes().resolve("$relink/$name").copyRecursively(target.resolve("$relink/$name"))
    }

    private val classpath get() = (jars() + classes()).joinToString(File.pathSeparator)

    @Test
    fun `a test plan from the command line equals the one the compiler API links`() {
        val application = fixtureSubset()
        val output = work.resolve("cli")
        val result = run(
            "--mode=test", "--roots=$base", "--application=$application", "--classpath=$classpath",
            "--out=$output", "--graph=${work.resolve("cli.json")}",
        )
        assertEquals(0, result.status, result.err)
        assertContains(result.out, "components")

        val direct = work.resolve("direct")
        KatalystAotCompiler.generate(
            listOf(application), classpath.split(File.pathSeparator).map(::File), Runtime.version().feature(), direct,
            work.resolve("direct.json"), rootsMode = RootsMode.UNION, rootsOverride = listOf(base),
        )
        assertEquals(tree(direct), tree(output))
        assertTrue(plan(output).testPlan)
    }

    @Test
    fun `equal arguments give equal output and an argument file expands to its lines`() {
        val application = fixtureSubset()
        val arguments = work.resolve("linker.args").apply {
            writeText(
                listOf(
                    "--mode=test", "--derive-roots", "--application=$application", "--classpath=$classpath",
                    "--out=${work.resolve("first")}", "--graph=${work.resolve("first.json")}",
                ).joinToString("\n", postfix = "\n"),
            )
        }
        assertEquals(0, run("@$arguments").status)
        val second = run(
            "--mode=test", "--derive-roots", "--application=$application", "--classpath=$classpath",
            "--out=${work.resolve("second")}", "--graph=${work.resolve("second.json")}",
        )
        assertEquals(0, second.status, second.err)
        assertEquals(tree(work.resolve("first")), tree(work.resolve("second")))
    }

    @Test
    fun `derived roots cover the packages of the application and of the extra sources`() {
        val application = fixtureSubset()
        val main = work.resolve("main").also { classes().resolve("$relink/RelinkBase.class").copyTo(it.resolve("$relink/RelinkBase.class")) }
        val result = run(
            "--mode=test", "--derive-roots", "--roots=extra.pkg", "--application=$application", "--packages-of=$main",
            "--classpath=$classpath", "--out=${work.resolve("derived")}", "--graph=${work.resolve("derived.json")}",
        )
        assertEquals(0, result.status, result.err)
        assertEquals(listOf("extra.pkg", base), plan(work.resolve("derived")).roots)
    }

    @Test
    fun `excluded fixture packages are left out of the derived coverage`() {
        val result = run(
            "--mode=test", "--derive-roots", "--exclude-roots=$base.two", "--application=${fixtureSubset()}",
            "--classpath=$classpath", "--out=${work.resolve("excluded")}", "--graph=${work.resolve("excluded.json")}",
        )
        assertEquals(0, result.status, result.err)
        val plan = plan(work.resolve("excluded"))
        assertEquals(listOf("$base.one"), plan.roots)
        assertTrue(plan.components.none { it.name.startsWith("$base.two.") })
    }

    @Test
    fun `an excluded package inside a covered root is refused rather than silently linked`() {
        val application = work.resolve("whole").also { classes().resolve(relink).copyRecursively(it.resolve(relink)) }
        val result = run(
            "--mode=test", "--derive-roots", "--exclude-roots=$base.two", "--application=$application",
            "--classpath=$classpath", "--out=${work.resolve("refused")}", "--graph=${work.resolve("refused.json")}",
        )
        assertEquals(2, result.status)
        assertContains(result.err, "lies inside covered root")
        assertFalse(work.resolve("refused").exists())
    }

    @Test
    fun `a production plan needs its entry point and its roots`() {
        val application = fixtureSubset()
        val common = arrayOf("--application=$application", "--classpath=$classpath", "--out=${work.resolve("production")}",
            "--graph=${work.resolve("production.json")}")
        assertEquals(2, run("--mode=production", "--roots=$base.one", *common).status)

        val linked = run("--mode=production", "--main-class=example.Main", "--roots=$base.one", *common)
        assertEquals(0, linked.status, linked.err)
        val plan = plan(work.resolve("production"))
        assertEquals(listOf("$base.one"), plan.roots)
        assertEquals("example.Main", plan.mainClass)
        assertFalse(plan.testPlan)

        val empty = run("--mode=production", "--main-class=example.Main", "--roots=", *common)
        assertEquals(1, empty.status)
        assertContains(empty.err, "scanPackages is empty")
    }

    @Test
    fun `malformed invocations are usage errors and write nothing`() {
        val out = "--out=${work.resolve("none")}"
        val graph = "--graph=${work.resolve("none.json")}"
        val application = "--application=${fixtureSubset()}"
        assertEquals(2, run(application, out, graph).status)
        assertEquals(2, run("--mode=sideways", application, out, graph).status)
        assertEquals(2, run("--mode=test", application, out, graph).status)
        assertEquals(2, run("--mode=test", "--roots=$base", "--bogus=1", application, out, graph).status)
        assertEquals(2, run("--mode=test", "--roots=$base", "--exclude-roots=$base.two", application, out, graph).status)
        assertEquals(2, run("--mode=test", "--roots=$base", out, graph).status)
        assertEquals(2, run("@${work.resolve("missing.args")}").status)
        assertFalse(work.resolve("none").exists())
    }
}
