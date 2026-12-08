package io.github.darkryh.katalyst.aot

import io.github.darkryh.katalyst.core.di.KatalystContainer
import io.github.darkryh.katalyst.core.exception.BeanNotFoundException
import io.github.darkryh.katalyst.di.aot.AotCallSites
import io.github.darkryh.katalyst.di.injection.InjectNamed
import io.github.darkryh.katalyst.discovery.model.PlanFormat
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

    private fun <T> linked(vararg owners: Class<*>, block: (AotCallSites, List<Int>) -> T): T {
        val classes = File(javaClass.protectionDomain.codeSource.location.toURI())
        ClassFiles(listOf(classes), emptyList(), Runtime.version().feature()).use { files ->
            val callables = Callables(files)
            val emitter = CallSiteEmitter(output)
            val indexes = owners.map { owner ->
                val node = assertNotNull(files.facts(owner.name))
                val facts = assertNotNull(callables.constructor(node))
                assertNull(facts.fallback, "${owner.name} should be direct")
                emitter.constructor(node.name, facts.descriptor, facts.defaultsDescriptor, facts.dependencies, facts.helper)
            }
            emitter.finish()
            // The package-private fixture must share a runtime package (same loader) with its generated helper, as it
            // does in a real application where everything is on the system class path.
            val urls = arrayOf(output.toURI().toURL(), classes.toURI().toURL())
            object : URLClassLoader(urls, javaClass.classLoader) {
                override fun loadClass(name: String, resolve: Boolean): Class<*> =
                    if (name.contains("PrivateHolder")) synchronized(getClassLoadingLock(name)) {
                        findLoadedClass(name) ?: findClass(name)
                    } else super.loadClass(name, resolve)
            }.use { loader ->
                val sites = loader.loadClass(PlanFormat.CALL_SITES).asSubclass(AotCallSites::class.java)
                    .getConstructor().newInstance()
                return block(sites, indexes)
            }
        }
    }

    @Test
    fun `emitted Kotlin internal constructor resolves qualifiers and nullable arguments`() =
        linked(DirectFixture::class.java) { sites, (index) ->
            val calls = mutableListOf<Pair<KClass<*>, String?>>()
            val fixture = sites.create(index, RecordingContainer(calls)) as DirectFixture
            assertEquals(42, fixture.number)
            assertNull(fixture.optional)
            assertEquals(listOf<Pair<KClass<*>, String?>>(Int::class to "number", String::class to null), calls)
        }

    @Test
    fun `Kotlin defaults use the synthetic constructor and keep defaults when unbound`() =
        linked(DefaultFixture::class.java, ManyDefaults::class.java) { sites, (single, many) ->
            val calls = mutableListOf<Pair<KClass<*>, String?>>()
            val defaulted = sites.create(single, RecordingContainer(calls)) as DefaultFixture
            assertEquals("default", defaulted.name)
            assertEquals(listOf<Pair<KClass<*>, String?>>(String::class to null), calls)

            val bound = sites.create(single, RecordingContainer(mutableListOf(), mapOf(String::class to "bound"))) as DefaultFixture
            assertEquals("bound", bound.name)

            val mixed = sites.create(many, RecordingContainer(mutableListOf(), mapOf(Long::class to 7L, String::class to "x"))) as ManyDefaults
            assertEquals(1, mixed.first)
            assertEquals(7L, mixed.second)
            assertEquals("x", mixed.third)
            assertEquals(true, mixed.fourth)
        }

    @Test
    fun `private nested components are constructed through a same-package helper`() =
        linked(PrivateHolder.make()) { sites, (index) ->
            assertEquals("hello", (sites.create(index, RecordingContainer(mutableListOf())) as Any).toString())
        }

    @Test
    fun `value class adaptation and private constructors stay on the callable path`() {
        val classes = File(javaClass.protectionDomain.codeSource.location.toURI())
        ClassFiles(listOf(classes), emptyList(), Runtime.version().feature()).use { files ->
            val callables = Callables(files)
            val adapted = assertNotNull(callables.constructor(assertNotNull(files.facts(ValueFixture::class.java.name))))
            assertNotNull(adapted.fallback)
            assertEquals(Wrapped::class.java.name, adapted.dependencies.single().type)
            val hidden = assertNotNull(callables.constructor(assertNotNull(files.facts(HiddenConstructor::class.java.name))))
            assertEquals("JVM access", hidden.fallback)
        }
    }

    @Test
    fun `well-known property candidates are a superset of mutable properties`() {
        val classes = File(javaClass.protectionDomain.codeSource.location.toURI())
        ClassFiles(listOf(classes), emptyList(), Runtime.version().feature()).use { files ->
            val callables = Callables(files)
            assertTrue(!callables.mayInjectProperties(assertNotNull(files.facts(DefaultFixture::class.java.name))))
            assertTrue(callables.mayInjectProperties(assertNotNull(files.facts(TransactionalFixture::class.java.name))))
            assertTrue(callables.mayInjectProperties(assertNotNull(files.facts(InheritingFixture::class.java.name))))
        }
    }
}

class DirectFixture internal constructor(@InjectNamed("number") val number: Int, val optional: String?)
open class TransactionalFixture {
    var manager: io.github.darkryh.katalyst.transactions.manager.DatabaseTransactionManager? = null
}

class InheritingFixture : TransactionalFixture()
class DefaultFixture(val name: String = "default")
class ManyDefaults(val first: Int = 1, val second: Long = 2L, val third: String = "three", val fourth: Boolean = true)

object PrivateHolder {
    private class Hidden(val text: String = "hello") {
        override fun toString() = text
    }

    fun make(): Class<*> = Hidden::class.java
}

class HiddenConstructor private constructor(val name: String) {
    companion object { fun make() = HiddenConstructor("x") }
}

@JvmInline
value class Wrapped(val value: String)

class ValueFixture(val wrapped: Wrapped)

private class RecordingContainer(
    private val calls: MutableList<Pair<KClass<*>, String?>>,
    private val bound: Map<KClass<*>, Any> = emptyMap(),
) : KatalystContainer {
    @Suppress("UNCHECKED_CAST")
    override fun <T : Any> get(type: KClass<T>, qualifier: String?): T {
        calls += type to qualifier
        if (type == Int::class && qualifier == "number") return 42 as T
        bound[type]?.let { return it as T }
        throw BeanNotFoundException(type, qualifier)
    }

    override fun <T : Any> getOrNull(type: KClass<T>, qualifier: String?): T? = null
    override fun <T : Any> getAll(type: KClass<T>): List<T> = emptyList()
    override fun contains(type: KClass<*>, qualifier: String?): Boolean = false
}
