package io.github.darkryh.katalyst.aotchecks

import io.github.darkryh.katalyst.aot.ClassFiles
import io.github.darkryh.katalyst.aot.KatalystAotCompiler
import io.github.darkryh.katalyst.aot.NativeReflection
import io.github.darkryh.katalyst.core.component.Service
import io.github.darkryh.katalyst.core.di.KatalystContainer
import io.github.darkryh.katalyst.di.aot.AotCallSites
import io.github.darkryh.katalyst.discovery.model.PlanData
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes.*
import java.io.DataInputStream
import java.io.File
import java.lang.reflect.Proxy
import java.net.URLClassLoader
import kotlin.test.Test
import kotlin.test.assertEquals

/** An application of 500 services, half of them package-private, linked by the real compiler. */
class LargeRegistryTest {
    @TempDir
    lateinit var work: File

    private val services = 500
    private val jars = System.getProperty("java.class.path").split(File.pathSeparator)
        .map(::File).filter { it.isFile && it.extension == "jar" }

    private fun type(name: String, access: Int, vararg interfaces: String, body: ClassWriter.() -> Unit = {}) {
        val writer = ClassWriter(0)
        writer.visit(V21, access, name, null, "java/lang/Object", interfaces)
        writer.body()
        writer.visitEnd()
        work.resolve("app/$name.class").apply { parentFile.mkdirs(); writeBytes(writer.toByteArray()) }
    }

    /** `S1(S0, Port0)`, `S2(S1, Port1)` and so on: each has an alias and asks for its neighbour by class and by alias. */
    private fun link(): PlanData {
        repeat(services) { index ->
            val visibility = if (index % 2 == 0) ACC_PUBLIC else 0
            type("bulk/Port$index", visibility or ACC_INTERFACE or ACC_ABSTRACT)
            val parameters = if (index == 0) "" else "Lbulk/S${index - 1};Lbulk/Port${index - 1};"
            type("bulk/S$index", visibility or ACC_SUPER, Service::class.java.name.replace('.', '/'), "bulk/Port$index") {
                visitMethod(visibility, "<init>", "($parameters)V", null, null).apply {
                    visitCode()
                    visitVarInsn(ALOAD, 0)
                    visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
                    visitInsn(RETURN)
                    visitMaxs(1, 3)
                    visitEnd()
                }
                visitMethod(ACC_STATIC, "<clinit>", "()V", null, null).apply {
                    visitCode()
                    visitLdcInsn("bulk.S$index")
                    visitMethodInsn(INVOKESTATIC, Initialized::class.java.name.replace('.', '/'), "add", "(Ljava/lang/String;)V", false)
                    visitInsn(RETURN)
                    visitMaxs(1, 0)
                    visitEnd()
                }
            }
        }
        KatalystAotCompiler.generate(listOf(work.resolve("app")), jars, Runtime.version().feature(), work.resolve("out"),
            work.resolve("graph.json"), rootsOverride = listOf("bulk"), mainClass = "bulk.Main")
        return work.resolve("out/${PlanFormat.RESOURCE}").inputStream().use { PlanFormat.read(DataInputStream(it)) }
    }

    @Test
    fun `an application with 500 services needs no reflective registration of its own types`() {
        val plan = link()
        assertEquals(services, plan.components.size)
        val json = ClassFiles(listOf(work.resolve("app")), jars, Runtime.version().feature()).use { files ->
            NativeReflection(files).also { it.plan(plan) }.json()
        }
        val types = Json.parseToJsonElement(json).jsonObject.getValue("reflection").jsonArray
            .map { it.jsonObject.getValue("type").jsonPrimitive.content }
        assertEquals(listOf(PlanFormat.CALL_SITES), types)
    }

    @Test
    fun `using one type loads no other and initializes nothing`() {
        val plan = link()
        val loaded = mutableListOf<String>()
        val urls = listOf("app", "out").map { work.resolve(it).toURI().toURL() }.toTypedArray()
        object : URLClassLoader(urls, javaClass.classLoader) {
            override fun findClass(name: String): Class<*> = super.findClass(name).also { loaded += name }
        }.use { loader ->
            val sites = Class.forName(PlanFormat.CALL_SITES, true, loader).getDeclaredConstructor().newInstance() as AotCallSites
            for (name in listOf("bulk.S400", "bulk.S401", "bulk.Port403")) {
                loaded.clear()
                assertEquals(name, sites.type(plan.types.indexOf(name)).name)
                // Loading a service also loads its own supertype.
                assertEquals(setOf(name, name.replace("S", "Port")), loaded.filterTo(hashSetOf()) { it in plan.types })
            }
            assertEquals(emptyList(), Initialized.names)
            val container = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(KatalystContainer::class.java)) { _, _, _ ->
                error("a constructor without parameters does not query the container")
            } as KatalystContainer
            val first = plan.components.single { it.name == "bulk.S0" }
            assertEquals("bulk.S0", sites.create(first.factory, container).javaClass.name)
            assertEquals(listOf("bulk.S0"), Initialized.names)
        }
    }

    /** Called by the static initializer of each generated service. */
    object Initialized {
        val names = mutableListOf<String>()

        @JvmStatic
        fun add(name: String) {
            names += name
        }
    }
}
