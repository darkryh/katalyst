package io.github.darkryh.katalyst.aot

import io.github.darkryh.katalyst.aot.javafixtures.JavaDep
import io.github.darkryh.katalyst.aot.javafixtures.JavaMulti
import io.github.darkryh.katalyst.aot.javafixtures.JavaNullable
import io.github.darkryh.katalyst.aot.javafixtures.JavaQualified
import io.github.darkryh.katalyst.aot.javafixtures.JavaSingle
import io.github.darkryh.katalyst.core.di.KatalystContainer
import io.github.darkryh.katalyst.core.exception.BeanNotFoundException
import io.github.darkryh.katalyst.di.aot.AotCallSites
import io.github.darkryh.katalyst.di.invocation.CallableInvoker
import io.github.darkryh.katalyst.di.invocation.ParameterResolver
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.URLClassLoader
import kotlin.reflect.KClass
import kotlin.reflect.KParameter
import kotlin.reflect.full.primaryConstructor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Every constructor shape the emitter calls directly must behave exactly like the reflective call it replaces: the same
 * instance, the same container requests in the same order, and the same failure when a dependency is missing.
 */
class GeneratedConstructorInvocationTest {
    @TempDir
    lateinit var output: File

    private val javaPackagePrivate = Class.forName("io.github.darkryh.katalyst.aot.javafixtures.JavaPackagePrivate")

    private fun reflective(type: KClass<*>, container: KatalystContainer): Result<Any> = runCatching {
        val constructor = type.primaryConstructor ?: type.constructors.minByOrNull { c ->
            c.parameters.count { it.kind == KParameter.Kind.VALUE && !it.isOptional }
        }!!
        CallableInvoker.callConstructor(constructor, ParameterResolver(container), type.qualifiedName ?: "component")
    }

    private fun describe(result: Result<Any>): String = result.fold({ value ->
        value.javaClass.name + value.javaClass.declaredFields.filterNot { it.isSynthetic }.sortedBy { it.name }
            .joinToString(prefix = "{", postfix = "}") { field ->
                field.isAccessible = true
                "${field.name}=${field.get(value).let { if (it is JavaDep || it == null) it?.javaClass?.simpleName else it }}"
            }
    }, { error -> generateSequence(error) { it.cause }.joinToString(" <- ") { "${it.javaClass.name}: ${it.message}" } })

    private fun compare(vararg types: Class<*>, bound: Map<KClass<*>, Any>) {
        val classes = File(javaClass.protectionDomain.codeSource.location.toURI())
        val javaClasses = File(javaClass.protectionDomain.codeSource.location.toURI()).parentFile.parentFile.resolve("java/test")
        ClassFiles(listOf(classes, javaClasses).filter(File::exists), emptyList(), Runtime.version().feature()).use { files ->
            val callables = Callables(files)
            val emitter = CallSiteEmitter(output)
            val indexes = types.map { type ->
                val facts = assertNotNull(callables.constructor(assertNotNull(files.facts(type.name))))
                assertNull(facts.fallback, "${type.name} should be direct")
                emitter.constructor(type.name.internalName(), facts.descriptor, facts.defaultsDescriptor, facts.dependencies,
                    facts.helper, facts.accessorDescriptor, facts.unboxed)
            }
            emitter.finish()
            val urls = arrayOf(output.toURI().toURL(), classes.toURI().toURL(), javaClasses.toURI().toURL())
            object : URLClassLoader(urls, javaClass.classLoader) {
                override fun loadClass(name: String, resolve: Boolean): Class<*> =
                    // Package-private fixtures share a runtime package only when generated helpers and classes share a loader.
                    if (name.contains("JavaPackagePrivate") || name.contains("aot.generated") || name.contains("KatalystAotAccess")) {
                        synchronized(getClassLoadingLock(name)) { findLoadedClass(name) ?: findClass(name) }
                    } else super.loadClass(name, resolve)
            }.use { loader ->
                val sites = loader.loadClass(PlanFormat.CALL_SITES).asSubclass(AotCallSites::class.java).getConstructor().newInstance()
                types.forEachIndexed { position, type ->
                    for ((label, values) in listOf("bound" to bound, "unbound" to emptyMap())) {
                        val expectedCalls = mutableListOf<Pair<KClass<*>, String?>>()
                        val actualCalls = mutableListOf<Pair<KClass<*>, String?>>()
                        val expected = describe(reflective(Class.forName(type.name, false, loader).kotlin,
                            Recording(expectedCalls, values)))
                        val actual = describe(runCatching { sites.create(indexes[position], Recording(actualCalls, values)) })
                        assertEquals(expectedCalls, actualCalls, "${type.simpleName} ($label) container requests")
                        // Instances come from different loaders for the package-private fixture; compare by shape.
                        assertEquals(expected, actual, "${type.simpleName} ($label)")
                    }
                }
            }
        }
    }

    private val dep = JavaDep()
    private val common = mapOf<KClass<*>, Any>(
        JavaDep::class to dep, List::class to listOf("a"), Int::class to 5, String::class to "s",
        Wrapped::class to Wrapped("w"), Count::class to Count(3),
    )

    @Test
    fun `value class parameters are unboxed and match the reflective call`() =
        compare(ValueFixture::class.java, CountFixture::class.java, bound = common)

    @Test
    fun `private constructors are reached through the compiler's accessor and match`() =
        compare(HiddenConstructor::class.java, bound = common)

    @Test
    fun `Java classes are constructed directly and match`() =
        compare(JavaSingle::class.java, JavaNullable::class.java, JavaQualified::class.java, javaPackagePrivate,
            bound = common + (JavaDep::class to dep))

    @Test
    fun `shapes without a legal direct call stay reflective`() {
        val classes = File(javaClass.protectionDomain.codeSource.location.toURI())
        val javaClasses = classes.parentFile.parentFile.resolve("java/test")
        ClassFiles(listOf(classes, javaClasses), emptyList(), Runtime.version().feature()).use { files ->
            val callables = Callables(files)
            fun reason(type: Class<*>) = assertNotNull(callables.constructor(assertNotNull(files.facts(type.name)))).fallback
            assertEquals("JVM access", reason(NoAccessor::class.java))
            assertEquals("inner class receiver", reason(OuterFixture.InnerComponent::class.java))
            assertEquals("Kotlin/JVM parameter adaptation", reason(NullableValueFixture::class.java))
            assertEquals("Java constructor ambiguity", reason(JavaMulti::class.java))
        }
    }

    @Test
    fun `constructors without a direct call are exact JVM members and illegal shapes fail the build`() {
        val classes = File(javaClass.protectionDomain.codeSource.location.toURI())
        val javaClasses = classes.parentFile.parentFile.resolve("java/test")
        ClassFiles(listOf(classes, javaClasses), emptyList(), Runtime.version().feature()).use { files ->
            val callables = Callables(files)
            fun facts(type: Class<*>) = callables.constructorForPlan(assertNotNull(files.facts(type.name)))
            fun failure(type: Class<*>) = kotlin.test.assertFailsWith<IllegalStateException> { facts(type) }.message.orEmpty()

            assertEquals("JVM access", assertNotNull(facts(NoAccessor::class.java)).fallback)
            assertNotNull(facts(ValueFixture::class.java))
            assertNotNull(facts(CountFixture::class.java))
            for ((type, reason) in listOf(
                OuterFixture.InnerComponent::class.java to "inner class requires an outer receiver",
                JavaMulti::class.java to "multiple Java constructors have the same minimum arity",
            )) {
                val message = failure(type)
                assertEquals(true, message.startsWith("Unsupported Katalyst invocation ${type.name}.<init>") && reason in message, message)
            }
        }
    }

    private class Recording(
        private val calls: MutableList<Pair<KClass<*>, String?>>,
        private val bound: Map<KClass<*>, Any>,
    ) : KatalystContainer {
        @Suppress("UNCHECKED_CAST")
        override fun <T : Any> get(type: KClass<T>, qualifier: String?): T {
            calls += type to qualifier
            bound[type]?.let { return it as T }
            throw BeanNotFoundException(type, qualifier)
        }

        override fun <T : Any> getOrNull(type: KClass<T>, qualifier: String?): T? = null
        override fun <T : Any> getAll(type: KClass<T>): List<T> = emptyList()
        override fun contains(type: KClass<*>, qualifier: String?): Boolean = false
    }
}
