package io.github.darkryh.katalyst.aotchecks

import io.github.darkryh.katalyst.di.aot.AotPlanAccess
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes.*
import java.io.File
import java.net.URLClassLoader
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class BootSectionTest {
    @TempDir
    lateinit var work: File

    @AfterTest
    fun reset() = AotPlanAccess.reset()

    @Test
    @Suppress("DEPRECATION") // The separately compiled test bridge stays until the test-fixtures integration.
    fun `capturing a boot keeps its bytes and loader together across reset and selection`() {
        loader("first").use { first ->
            loader("second").use { second ->
                val payload = byteArrayOf(1)
                AotPlanAccess.installForTesting(mapOf("feature" to payload), first)
                val captured = assertNotNull(AotPlanAccess.current())
                payload[0] = 4
                assertNotNull(captured.section("feature"))[0] = 3
                AotPlanAccess.reset()
                assertNull(AotPlanAccess.current())
                AotPlanAccess.installForTesting(mapOf("feature" to byteArrayOf(2)), second)
                val next = assertNotNull(AotPlanAccess.current())

                assertContentEquals(byteArrayOf(1), captured.section("feature"))
                assertContentEquals(byteArrayOf(2), next.section("feature"))
                assertEquals(first, captured.generated("section.Generated", Any::class.java).javaClass.classLoader)
                assertEquals(second, next.generated("section.Generated", Any::class.java).javaClass.classLoader)
            }
        }
    }

    private fun loader(id: String): URLClassLoader {
        val output = work.resolve(id)
        val writer = ClassWriter(0)
        writer.visit(V21, ACC_PUBLIC, "section/Generated", null, "java/lang/Object", null)
        writer.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null).apply {
            visitCode()
            visitVarInsn(ALOAD, 0)
            visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
            visitInsn(RETURN)
            visitMaxs(1, 1)
            visitEnd()
        }
        writer.visitEnd()
        output.resolve("section/Generated.class").apply { parentFile.mkdirs(); writeBytes(writer.toByteArray()) }
        return URLClassLoader(arrayOf(output.toURI().toURL()), null)
    }
}
