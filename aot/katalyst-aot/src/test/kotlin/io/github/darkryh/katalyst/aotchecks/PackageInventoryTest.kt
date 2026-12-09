package io.github.darkryh.katalyst.aotchecks

import io.github.darkryh.katalyst.aot.GraphExport
import io.github.darkryh.katalyst.aot.KatalystAotCompiler
import io.github.darkryh.katalyst.aot.RootsMode
import io.github.darkryh.katalyst.aot.internalName
import io.github.darkryh.katalyst.conventions.KatalystConventions
import io.github.darkryh.katalyst.discovery.model.ClasspathSeal
import io.github.darkryh.katalyst.discovery.model.PlanComponent
import io.github.darkryh.katalyst.discovery.model.PlanData
import io.github.darkryh.katalyst.discovery.model.PlanDependency
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import io.github.darkryh.katalyst.discovery.model.PlanRelink
import io.github.darkryh.katalyst.discovery.model.PlanRoute
import io.github.darkryh.katalyst.discovery.model.ViewIndex
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes.*
import java.io.DataInputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PackageInventoryTest {
    @TempDir
    lateinit var work: File

    private val marker = KatalystConventions.COMPONENT.internalName()
    private val jars = System.getProperty("java.class.path").split(File.pathSeparator)
        .map(::File).filter { it.isFile && it.extension == "jar" }

    private fun classFile(
        name: String, parent: String = "java/lang/Object", interfaces: List<String> = emptyList(),
        dependency: String? = null, route: Boolean = false,
    ): ByteArray = ClassWriter(0).apply {
        visit(V17, ACC_PUBLIC or ACC_SUPER, name, null, parent, interfaces.toTypedArray())
        val constructor = if (dependency == null) "()V" else "(L$dependency;)V"
        visitMethod(ACC_PUBLIC, "<init>", constructor, null, null).apply {
            visitCode()
            visitVarInsn(ALOAD, 0)
            visitMethodInsn(INVOKESPECIAL, parent, "<init>", "()V", false)
            visitInsn(RETURN)
            visitMaxs(1, if (dependency == null) 1 else 2)
            visitEnd()
        }
        if (route) visitMethod(ACC_PUBLIC or ACC_STATIC, "install", "(Lio/ktor/server/routing/Route;)V", null, null).apply {
            visitCode()
            visitMethodInsn(INVOKESTATIC, "io/github/darkryh/katalyst/ktor/builder/RoutingBuilderKt", "katalystRouting", "()V", false)
            visitInsn(RETURN)
            visitMaxs(0, 1)
            visitEnd()
        }
        visitEnd()
    }.toByteArray()

    private fun jar(name: String, entries: Map<String, ByteArray>, multiRelease: Boolean = false): File =
        work.resolve("$name.jar").also { output ->
            ZipOutputStream(output.outputStream()).use { zip ->
                val contents = if (multiRelease) mapOf(
                    "META-INF/MANIFEST.MF" to "Manifest-Version: 1.0\r\nMulti-Release: true\r\n\r\n".toByteArray(),
                ) + entries else entries
                for ((path, bytes) in contents) {
                    zip.putNextEntry(ZipEntry(path))
                    zip.write(bytes)
                    zip.closeEntry()
                }
            }
        }

    private data class Link(val plan: PlanData, val output: File)

    private fun link(
        application: List<File>, dependencies: List<File>, roots: List<String>,
        javaVersion: Int = 21, testPlan: Boolean = false,
    ): Link {
        val output = work.resolve("plan")
        KatalystAotCompiler.generate(
            application, dependencies + jars, javaVersion, output, work.resolve("graph.json"),
            rootsMode = if (testPlan) RootsMode.UNION else RootsMode.SINGLE_VIEW, rootsOverride = roots,
            mainClass = if (testPlan) null else "example.Main",
        )
        val plan = output.resolve(PlanFormat.RESOURCE).inputStream().use { PlanFormat.read(DataInputStream(it)) }
        return Link(plan, output)
    }

    @Test
    fun `roots include exact and descendant packages in jars without admitting external ancestors`() {
        val jar = jar("inherited", mapOf(
            "a/b/Child.class" to classFile("a/b/Child", parent = "a/bc/OutsideKt"),
            "a/b/deep/Descendant.class" to classFile("a/b/deep/Descendant", interfaces = listOf(marker)),
            "a/b/RoutesKt.class" to classFile("a/b/RoutesKt", route = true),
            "a/bc/OutsideKt.class" to classFile("a/bc/OutsideKt", interfaces = listOf(marker), route = true),
        ))
        val plan = link(emptyList(), listOf(jar), listOf("a.b")).plan
        assertEquals(setOf("a.b.Child", "a.b.deep.Descendant"), plan.components.map { it.name }.toSet())
        assertEquals(listOf("a.b.RoutesKt"), plan.routes.map { it.owner })
        val nodes = Json.parseToJsonElement(work.resolve("graph.json").readText()).jsonObject.getValue("nodes").jsonArray
        assertEquals(setOf("inherited.jar"), nodes.map {
            it.jsonObject.getValue("attributes").jsonObject.getValue("artifact").jsonPrimitive.content
        }.toSet())
    }

    @Test
    fun `the first class definition wins in both application and dependency entries`() {
        val ordinary = jar("ordinary", mapOf("a/b/Shared.class" to classFile("a/b/Shared")))
        val component = jar("component", mapOf("a/b/Shared.class" to classFile("a/b/Shared", interfaces = listOf(marker))))
        assertTrue(link(listOf(ordinary), listOf(component), listOf("a.b")).plan.components.isEmpty())
        assertTrue(link(emptyList(), listOf(ordinary, component), listOf("a.b")).plan.components.isEmpty())
        val winner = link(listOf(component), listOf(ordinary), listOf("a.b")).plan
        assertEquals(listOf("a.b.Shared"), winner.components.map { it.name })
        assertEquals(winner.classpath.archive, ClasspathSeal.linkedArchive(listOf(component) + jars, 21).first)
    }

    @Test
    fun `multi-release selection applies before checking subsequent classpath entries`() {
        val mr = jar("multi-release", mapOf(
            "a/b/Shared.class" to classFile("a/b/Shared"),
            "META-INF/versions/22/a/b/Shared.class" to classFile("a/b/Shared", interfaces = listOf(marker)),
            "META-INF/versions/22/a/b/VersionOnly.class" to classFile("a/b/VersionOnly", interfaces = listOf(marker)),
        ), multiRelease = true)
        val fallback = jar("fallback", mapOf("a/b/Shared.class" to classFile("a/b/Shared", interfaces = listOf(marker))))
        val low = link(emptyList(), listOf(mr, fallback), listOf("a.b"), javaVersion = 21).plan
        val high = link(emptyList(), listOf(mr, fallback), listOf("a.b"), javaVersion = 22).plan
        assertTrue(low.components.isEmpty())
        assertEquals(setOf("a.b.Shared", "a.b.VersionOnly"), high.components.map { it.name }.toSet())
        assertTrue(low.classpath.archive != high.classpath.archive)
        assertEquals(high.classpath.archive, ClasspathSeal.linkedArchive(listOf(mr) + jars, 22).first)
    }

    @Test
    fun `coverage containing a cycle can link a selected view without that cycle`() {
        val jar = jar("cycles", mapOf(
            "a/b/First.class" to classFile("a/b/First", interfaces = listOf(marker), dependency = "a/c/Second"),
            "a/c/Second.class" to classFile("a/c/Second", interfaces = listOf(marker), dependency = "a/b/First"),
        ))
        val direct = link(emptyList(), listOf(jar), listOf("a.b")).plan
        assertEquals(listOf("a.b.First"), direct.order)
        val (test, output) = link(emptyList(), listOf(jar), listOf("a"), testPlan = true)
        assertTrue(test.testPlan && test.order.isEmpty())
        val index = output.resolve(ViewIndex.RESOURCE).inputStream().use { ViewIndex.read(DataInputStream(it)) }
        val selected = PlanRelink.relink(test, index, listOf("a.b"))
        assertEquals(direct.order, selected.order)
        assertTrue(selected.components.single().dependencies.single().open)
        assertContains(assertFailsWith<IllegalStateException> {
            PlanRelink.relink(test, index, listOf("a"))
        }.message.orEmpty(), "Katalyst dependency cycle")
        assertContains(assertFailsWith<IllegalStateException> {
            link(emptyList(), listOf(jar), listOf("a"))
        }.message.orEmpty(), "Katalyst dependency cycle")
    }

    @Test
    fun `the graph describes direct and reflective route invocation`() {
        val route = PlanRoute("a.b.RoutesKt", "direct", "(Lio/ktor/server/routing/Route;)V", 0, false, 0)
        val plan = PlanData(
            listOf("a.b"), 21, ClasspathSeal("", emptyList()), emptyMap(), emptyList(), emptyList(), emptyList(),
            emptyList(), listOf(route, route.copy(name = "reflective", installer = PlanFormat.NO_CALL_SITE)),
        )
        val graph = work.resolve("routes.json")
        GraphExport.write(graph, plan)
        val nodes = Json.parseToJsonElement(graph.readText()).jsonObject.getValue("nodes").jsonArray
        assertEquals(listOf("direct", "reflective"), nodes.map {
            it.jsonObject.getValue("attributes").jsonObject.getValue("invocation").jsonPrimitive.content
        })
    }

    @Test
    fun `the graph carries duplicate binding and missing dependency diagnostics`() {
        fun row(name: String, aliases: List<String>, dependencies: List<PlanDependency> = emptyList()) = PlanComponent(
            name, aliases, emptyList(), emptyList(), true, true, dependencies, null, PlanFormat.NO_CALL_SITE, null, false,
        )
        val needs = PlanDependency("a.b.Absent", "absent", null, optional = false, nullable = false, open = true)
        val plan = PlanData(
            listOf("a.b"), 21, ClasspathSeal("", emptyList()), emptyMap(),
            listOf(row("a.b.One", listOf("a.b.Port")), row("a.b.Two", listOf("a.b.Port"), listOf(needs))),
            emptyList(), emptyList(), emptyList(), emptyList(),
        )
        val graph = work.resolve("diagnostics.json")
        GraphExport.write(graph, plan)
        val diagnostics = Json.parseToJsonElement(graph.readText()).jsonObject.getValue("diagnostics").jsonArray
        assertEquals(listOf("DUPLICATE_BINDING", "MISSING_DEPENDENCY"), diagnostics.map {
            it.jsonObject.getValue("kind").jsonPrimitive.content
        })
    }
}
