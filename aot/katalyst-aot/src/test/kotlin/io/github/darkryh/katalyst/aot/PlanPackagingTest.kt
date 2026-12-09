package io.github.darkryh.katalyst.aot

import io.github.darkryh.katalyst.discovery.model.ArchiveSeal
import io.github.darkryh.katalyst.discovery.model.ClasspathSeal
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import io.github.darkryh.katalyst.discovery.model.ZipDirectoryReader
import io.github.darkryh.katalyst.discovery.model.ViewIndex
import org.junit.jupiter.api.io.TempDir
import java.io.DataInputStream
import java.io.File
import java.util.jar.JarFile
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlanPackagingTest {
    @TempDir
    lateinit var work: File

    private val main = "example.Main"
    private val roots = listOf("io.github.darkryh.katalyst.aot.fixture")
    private val javaVersion = Runtime.version().feature()
    private val fixtureClass = "io/github/darkryh/katalyst/aot/fixture/PackagingFixtureA.class"

    private fun testClasses(): File = File(javaClass.protectionDomain.codeSource.location.toURI())

    private fun runtimeJars(): List<File> = System.getProperty("java.class.path").split(File.pathSeparator)
        .map(::File).filter { it.isFile && it.extension == "jar" }

    private fun jar(file: File, entries: Map<String, ByteArray>, comment: String? = null): File {
        ZipOutputStream(file.outputStream()).use { zip ->
            comment?.let(zip::setComment)
            entries.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return file
    }

    /** Application = a private copy of the test classes (proves the output does not depend on the location). */
    private fun linked(name: String, application: File = copyOfClasses(name)): Pair<File, File> {
        val output = work.resolve("$name-plan")
        val graph = work.resolve("$name-graph.json")
        KatalystAotCompiler.generate(listOf(application), runtimeJars(), javaVersion, output, graph, rootsOverride = roots, mainClass = main)
        return output to graph
    }

    private fun copyOfClasses(name: String): File = work.resolve("$name-classes").also {
        testClasses().copyRecursively(it, overwrite = true)
    }

    private fun snapshot(directory: File): Map<String, List<Byte>> = directory.walkTopDown().filter { it.isFile }
        .associate { it.relativeTo(directory).invariantSeparatorsPath to it.readBytes().toList() }

    @Test
    fun `generation is byte identical for identical inputs and independent of location`() {
        val (first, firstGraph) = linked("a")
        val (second, secondGraph) = linked("b")
        assertTrue(snapshot(first).isNotEmpty() && PlanFormat.RESOURCE in snapshot(first))
        assertFalse(first.resolve(ViewIndex.RESOURCE).exists())
        assertEquals(snapshot(first), snapshot(second))
        assertContentEquals(firstGraph.readBytes(), secondGraph.readBytes())
    }

    @Test
    fun `deleted classes disappear from the regenerated plan and stale output is removed`() {
        val application = copyOfClasses("deleting")
        val (output, _) = linked("deleting", application)
        val before = plan(output)
        assertContains(before.components.map { it.name }, "io.github.darkryh.katalyst.aot.fixture.PackagingFixtureDeleted")
        val stale = output.resolve("stale.txt").apply { writeText("left over") }

        application.resolve("io/github/darkryh/katalyst/aot/fixture/PackagingFixtureDeleted.class").delete()
        KatalystAotCompiler.generate(
            listOf(application), runtimeJars(), javaVersion, output, work.resolve("g.json"),
            rootsOverride = roots, mainClass = main,
        )

        val after = plan(output)
        assertFalse("io.github.darkryh.katalyst.aot.fixture.PackagingFixtureDeleted" in after.components.map { it.name })
        assertContains(after.components.map { it.name }, "io.github.darkryh.katalyst.aot.fixture.PackagingFixtureB")
        assertFalse(stale.exists())
        assertNotEquals(before.classpath.application, after.classpath.application)
    }

    private fun plan(output: File) =
        output.resolve(PlanFormat.RESOURCE).inputStream().buffered().use { PlanFormat.read(DataInputStream(it)) }

    @Test
    fun `dependency jar rebuilt with the same name and length is detected`() {
        val first = jar(work.resolve("lib.jar"), mapOf("a/A.class" to "AAAA".toByteArray()))
        val before = ClasspathSeal.compute(emptyList(), listOf(first), javaVersion)
        assertEquals(before, ClasspathSeal.compute(emptyList(), listOf(first), javaVersion))
        val originalLength = first.length()
        // Same name, same entry names, same content length, different bytes: the old name+length seal missed this.
        jar(first, mapOf("a/A.class" to "BBBB".toByteArray()))
        assertEquals(originalLength, first.length())
        assertFalse(before.matches(ClasspathSeal.compute(emptyList(), listOf(first), javaVersion)))
    }

    @Test
    fun `central directory reader exposes entries comment and tolerates many entries`() {
        val many = jar(work.resolve("many.jar"), (0 until 70_000).associate { "p/C$it.class" to byteArrayOf(1) }, "hello")
        val directory = assertNotNull(ZipDirectoryReader().read(many))
        var count = 0
        directory.forEachEntry { name, _, size -> if (name.startsWith("p/C")) { count++; assertEquals(1L, size) } }
        assertEquals(70_000, count)
        assertEquals("hello", String(directory.comment))
        assertNull(ZipDirectoryReader().read(work.resolve("not-a-zip").apply { writeText("x".repeat(100)) }))
    }

    /** Merges effective class entries in classpath order, without writing ZIP directory entries. */
    private fun fat(name: String, application: File, planDirectory: File, relocate: Boolean = false): File {
        val archive = work.resolve("$name.jar")
        val seen = hashSetOf<String>()
        ZipOutputStream(archive.outputStream()).use { zip ->
            fun add(entry: String, bytes: ByteArray) {
                if (!seen.add(entry)) return
                zip.putNextEntry(ZipEntry(entry))
                zip.write(bytes)
                zip.closeEntry()
            }
            application.walkTopDown().filter { it.isFile }.forEach {
                val entry = it.relativeTo(application).invariantSeparatorsPath
                add(if (relocate && entry == fixtureClass) "relocated/$entry" else entry, it.readBytes())
            }
            runtimeJars().forEach { dependency ->
                JarFile(dependency, false, JarFile.OPEN_READ, Runtime.version()).use { jar ->
                    jar.versionedStream().use { entries ->
                        entries.filter { !it.isDirectory }.forEach { add(it.name, jar.getInputStream(it).readBytes()) }
                    }
                }
            }
            planDirectory.walkTopDown().filter { it.isFile }.forEach { add(it.relativeTo(planDirectory).invariantSeparatorsPath, it.readBytes()) }
        }
        return archive
    }

    @Test
    fun `an archive holding exactly the linked classes is sealed and verifies until it is modified`() {
        val application = copyOfClasses("sealed")
        val (plan, _) = linked("sealed", application)
        val archive = fat("sealed", application, plan)
        assertEquals("sealed", ArchiveSeal.seal(archive, plan))
        assertNull(ArchiveSeal.verify(archive))
        JarFile(archive).close() // a comment must not upset the JDK reader

        // Rewrite with an extra entry but the same comment: the directory changed, the seal must notice.
        val sealedComment = assertNotNull(JarFile(archive).use { it.comment })
        val tampered = work.resolve("tampered.jar")
        ZipOutputStream(tampered.outputStream()).use { zip ->
            zip.setComment(sealedComment)
            JarFile(archive).use { jar ->
                jar.entries().asSequence().forEach { entry ->
                    zip.putNextEntry(ZipEntry(entry.name))
                    if (!entry.isDirectory) zip.write(jar.getInputStream(entry).readBytes())
                    zip.closeEntry()
                }
            }
            zip.putNextEntry(ZipEntry("extra/Extra.class"))
            zip.write(byteArrayOf(1))
            zip.closeEntry()
        }
        assertContains(assertNotNull(ArchiveSeal.verify(tampered)), "modified after it was sealed")
    }

    @Test
    fun `an archive that was not sealed, or whose classes were relocated, is refused with a reason`() {
        val application = copyOfClasses("relocated")
        val (plan, _) = linked("relocated", application)
        val plain = fat("plain", application, plan)
        assertContains(assertNotNull(ArchiveSeal.verify(plain)), "no Katalyst seal")

        val relocated = fat("relocated", application, plan, relocate = true)
        val outcome = ArchiveSeal.seal(relocated, plan)
        assertContains(outcome, "not sealed")
        assertContains(outcome, "differ from the linked application")
        assertContains(assertNotNull(ArchiveSeal.verify(relocated)), "differ from the linked application")

        val missingPlan = work.resolve("missing-plan.jar")
        jar(missingPlan, mapOf("a/A.class" to byteArrayOf(1)))
        assertContains(ArchiveSeal.seal(missingPlan, plan), "generated entry")
        assertContains(assertNotNull(ArchiveSeal.verify(missingPlan)), "generated entry")
    }
}
