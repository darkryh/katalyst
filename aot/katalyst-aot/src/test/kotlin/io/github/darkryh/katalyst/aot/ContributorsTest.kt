package io.github.darkryh.katalyst.aot

import io.github.darkryh.katalyst.aot.spi.AotContext
import io.github.darkryh.katalyst.aot.spi.AotContribution
import io.github.darkryh.katalyst.aot.spi.AotContributor
import io.github.darkryh.katalyst.aot.spi.AotContributorDescriptors
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.File
import java.nio.file.Files
import java.util.ServiceConfigurationError
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotSame

class ContributorsTest {
    @Test
    fun `a required missing companion fails with its section and artifact coordinates`() = inDirectory { fixture ->
        val runtime = fixture.resolve("runtime.jar")
        descriptor(runtime, "ok")
        val failure = assertFailsWith<IllegalStateException> {
            link(fixture, listOf(runtime), emptyList())
        }
        assertContains(failure.message.orEmpty(), "Missing required AOT contributor 'ok'")
        assertContains(failure.message.orEmpty(), "fixture:companion:1")
        assertContains(failure.message.orEmpty(), "runtime.jar")
    }

    @Test
    fun `a provider loads in the isolated companion loader and contributes its section`() = inDirectory { fixture ->
        val companion = fixture.resolve("companion.jar")
        providers(companion, GoodContributor::class.java)
        ContributorLoader(listOf(companion)).use {
            assertEquals("ok", it.contributors.single().id)
            assertNotSame(GoodContributor::class.java.classLoader, it.contributors.single().javaClass.classLoader)
        }
        val runtime = fixture.resolve("runtime.jar")
        descriptor(runtime, "ok")
        assertContentEquals(byteArrayOf(1), link(fixture, listOf(runtime), listOf(companion)).getValue("ok"))
    }

    @Test
    fun `descriptor version follows the shared SPI and duplicate declared IDs fail`() = inDirectory { fixture ->
        val first = fixture.resolve("first.jar")
        val second = fixture.resolve("second.jar")
        descriptor(first, "ok", AotContributor.VERSION + 1)
        val wrong = assertFailsWith<IllegalArgumentException> { AotContributorDescriptors.read(listOf(first)) }
        assertContains(wrong.message.orEmpty(), "expected ${AotContributor.VERSION}")
        descriptor(first, "ok")
        descriptor(second, "ok")
        val duplicate = assertFailsWith<IllegalArgumentException> { AotContributorDescriptors.read(listOf(first, second)) }
        assertContains(duplicate.message.orEmpty(), "Duplicate AOT contributor section 'ok'")
        assertContains(duplicate.message.orEmpty(), "first.jar")
        assertContains(duplicate.message.orEmpty(), "second.jar")
    }

    @Test
    fun `duplicate providers cannot overwrite a section`() = inDirectory { fixture ->
        val companion = fixture.resolve("duplicates.jar")
        providers(companion, GoodContributor::class.java, DuplicateContributor::class.java)
        val failure = assertFailsWith<IllegalArgumentException> { link(fixture, emptyList(), listOf(companion)) }
        assertContains(failure.message.orEmpty(), "Duplicate AOT contributor section 'ok'")
        assertContains(failure.message.orEmpty(), GoodContributor::class.java.name)
        assertContains(failure.message.orEmpty(), DuplicateContributor::class.java.name)
    }

    @Test
    fun `missing provider and broken provider linkage retain the implementation name and cause`() = inDirectory { fixture ->
        val absent = fixture.resolve("absent.jar")
        jar(absent, mapOf(SERVICE_FILE to "example.AbsentProvider".toByteArray()))
        val missing = assertFailsWith<IllegalStateException> { link(fixture, emptyList(), listOf(absent)) }
        assertContains(missing.message.orEmpty(), "example.AbsentProvider")
        assertIs<ServiceConfigurationError>(missing.cause)
        val linked = fixture.resolve("broken.jar")
        providers(linked, MissingParentContributor::class.java)
        val broken = assertFailsWith<IllegalStateException> { link(fixture, emptyList(), listOf(linked)) }
        assertContains(broken.message.orEmpty(), MissingParentContributor::class.java.name)
        assertIs<LinkageError>(broken.cause)
    }

    @Test
    fun `a linkage failure while contributing reports the section and retains the original error`() = inDirectory { fixture ->
        val companion = fixture.resolve("broken.jar")
        providers(companion, BrokenContribution::class.java)
        val failure = assertFailsWith<IllegalStateException> { link(fixture, emptyList(), listOf(companion)) }
        assertContains(failure.message.orEmpty(), "'broken'")
        assertContains(failure.message.orEmpty(), "fixture dependency")
        assertIs<NoClassDefFoundError>(failure.cause)
    }

    @Test
    fun `fatal provider errors propagate through service loader wrapping`() = inDirectory { fixture ->
        val companion = fixture.resolve("fatal.jar")
        providers(companion, FatalProvider::class.java)
        val fatal = assertFailsWith<OutOfMemoryError> { link(fixture, emptyList(), listOf(companion)) }
        assertEquals("fixture fatal error", fatal.message)
    }

    @Test
    fun `duplicate generated class names fail before writing any contributed class`() = inDirectory { fixture ->
        val companion = fixture.resolve("duplicate-classes.jar")
        providers(companion, FirstGenerated::class.java, SecondGenerated::class.java)
        val failure = assertFailsWith<IllegalArgumentException> { link(fixture, emptyList(), listOf(companion)) }
        assertContains(failure.message.orEmpty(), "duplicate generated class")
        assertEquals(emptyList(), fixture.resolve("output").walkTopDown().filter(File::isFile).toList())
    }

    @Test
    fun `the linker context exposes manual app classes beyond DI roots and dependency classes under those roots`() =
        inDirectory { fixture ->
            val app = fixture.resolve("application.jar")
            jar(app, mapOf("outside/Manual.class" to service("outside/Manual")))
            val dependency = fixture.resolve("dependency.jar")
            jar(dependency, mapOf(
                "covered/Dependency.class" to service("covered/Dependency"),
                "outside/Uncovered.class" to service("outside/Uncovered"),
            ))
            ClassFiles(listOf(app), listOf(dependency), 21).use { files ->
                val context = LinkedContext(files, listOf("covered"), emptyMap())
                assertEquals(listOf("covered.Dependency", "outside.Manual"), context.applicationImplementations(SERVICE))
            }
        }

    private fun service(name: String): ByteArray = ClassWriter(0).apply {
        visit(Opcodes.V21, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", arrayOf(SERVICE.replace('.', '/')))
        visitEnd()
    }.toByteArray()

    private fun link(fixture: File, runtime: List<File>, companions: List<File>): Map<String, ByteArray> =
        ClassFiles(emptyList(), runtime, 21).use { files ->
            linkContributors(files, emptyList(), emptyMap(), companions, fixture.resolve("output")).first
        }

    private fun providers(file: File, vararg types: Class<*>) {
        val contents = types.associate { type ->
            val resource = type.name.replace('.', '/') + ".class"
            resource to checkNotNull(type.classLoader.getResourceAsStream(resource)).use { it.readBytes() }
        }
        jar(file, contents + (SERVICE_FILE to types.joinToString("\n") { it.name }.toByteArray()))
    }

    private fun descriptor(file: File, id: String, version: Int = AotContributor.VERSION) {
        jar(file, mapOf(AotContributorDescriptors.RESOURCE to "spi=$version\nsection=$id\ncompanion=fixture:companion:1\n".toByteArray()))
    }

    private fun jar(file: File, entries: Map<String, ByteArray>) {
        JarOutputStream(file.outputStream()).use { jar ->
            for ((name, bytes) in entries) {
                jar.putNextEntry(JarEntry(name))
                jar.write(bytes)
                jar.closeEntry()
            }
        }
    }

    private fun inDirectory(test: (File) -> Unit) {
        val fixture = Files.createTempDirectory("aot-contributors").toFile()
        try {
            test(fixture)
        } finally {
            fixture.deleteRecursively()
        }
    }

    companion object {
        private const val SERVICE_FILE = "META-INF/services/io.github.darkryh.katalyst.aot.spi.AotContributor"
        private const val SERVICE = "io.github.darkryh.katalyst.core.component.Service"
    }
}

class GoodContributor : AotContributor {
    override val id = "ok"
    override fun contribute(context: AotContext) = AotContribution(byteArrayOf(1))
}

class DuplicateContributor : AotContributor {
    override val id = "ok"
    override fun contribute(context: AotContext) = null
}

open class MissingParent

class MissingParentContributor : MissingParent(), AotContributor {
    override val id = "unloadable"
    override fun contribute(context: AotContext) = null
}

class BrokenContribution : AotContributor {
    override val id = "broken"
    override fun contribute(context: AotContext): AotContribution = throw NoClassDefFoundError("fixture dependency")
}

class FatalProvider : AotContributor {
    init {
        throw OutOfMemoryError("fixture fatal error")
    }

    override val id = "fatal"
    override fun contribute(context: AotContext) = null
}

class FirstGenerated : AotContributor {
    override val id = "first"
    override fun contribute(context: AotContext) = AotContribution(
        byteArrayOf(1), mapOf(PlanFormat.GENERATED_PACKAGE.replace('.', '/') + "/Same" to byteArrayOf(1)),
    )
}

class SecondGenerated : AotContributor {
    override val id = "second"
    override fun contribute(context: AotContext) = AotContribution(
        byteArrayOf(2), mapOf(PlanFormat.GENERATED_PACKAGE.replace('.', '/') + "/Same" to byteArrayOf(2)),
    )
}
