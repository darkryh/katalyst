package io.github.darkryh.katalyst.aot

import io.github.darkryh.katalyst.core.di.KatalystContainer
import io.github.darkryh.katalyst.core.exception.BeanNotFoundException
import io.github.darkryh.katalyst.di.aot.AotConstructor
import io.github.darkryh.katalyst.di.injection.InjectNamed
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.URLClassLoader
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GeneratedConstructorTest {
    @TempDir
    lateinit var output: File

    @Test
    fun `emitted Kotlin internal constructor resolves qualifiers and nullable arguments`() {
        val binaryName = DirectFixture::class.java.name
        val classes = File(DirectFixture::class.java.protectionDomain.codeSource.location.toURI())
        ClassFiles(listOf(classes), emptyList(), Runtime.version().feature()).use { files ->
            val node = assertNotNull(files.facts(binaryName))
            val facts = assertNotNull(Callables(files).constructor(node))
            assertNull(facts.fallback)
            val name = CallSiteEmitter(output).constructor(0, node.name, facts.descriptor, facts.dependencies)
            val calls = mutableListOf<Pair<KClass<*>, String?>>()
            val container = RecordingContainer(calls)
            URLClassLoader(arrayOf(output.toURI().toURL()), javaClass.classLoader).use { loader ->
                val factory = loader.loadClass(name).asSubclass(AotConstructor::class.java).getConstructor().newInstance()
                val fixture = factory.create(container) as DirectFixture
                assertEquals(42, fixture.number)
                assertNull(fixture.optional)
                assertEquals(listOf<Pair<KClass<*>, String?>>(Int::class to "number", String::class to null), calls)
            }
        }
    }

    @Test
    fun `Kotlin defaults and value class adaptation are kept on the callable path`() {
        val classes = File(javaClass.protectionDomain.codeSource.location.toURI())
        ClassFiles(listOf(classes), emptyList(), Runtime.version().feature()).use { files ->
            val callables = Callables(files)
            val defaulted = assertNotNull(callables.constructor(assertNotNull(files.facts(DefaultFixture::class.java.name))))
            assertEquals("Kotlin defaults", defaulted.fallback)
            assertTrue(defaulted.dependencies.single().optional)
            val adapted = assertNotNull(callables.constructor(assertNotNull(files.facts(ValueFixture::class.java.name))))
            assertNotNull(adapted.fallback)
            assertEquals(Wrapped::class.java.name, adapted.dependencies.single().type)
        }
    }
}

class DirectFixture internal constructor(@InjectNamed("number") val number: Int, val optional: String?)
class DefaultFixture(val name: String = "default")

@JvmInline
value class Wrapped(val value: String)

class ValueFixture(val wrapped: Wrapped)

private class RecordingContainer(private val calls: MutableList<Pair<KClass<*>, String?>>) : KatalystContainer {
    override fun <T : Any> get(type: KClass<T>, qualifier: String?): T {
        calls += type to qualifier
        if (type == Int::class && qualifier == "number") {
            @Suppress("UNCHECKED_CAST")
            return 42 as T
        }
        throw BeanNotFoundException(type, qualifier)
    }

    override fun <T : Any> getOrNull(type: KClass<T>, qualifier: String?): T? = null
    override fun <T : Any> getAll(type: KClass<T>): List<T> = emptyList()
    override fun contains(type: KClass<*>, qualifier: String?): Boolean = false
}
