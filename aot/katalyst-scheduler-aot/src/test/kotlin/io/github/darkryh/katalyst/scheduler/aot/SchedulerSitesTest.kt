package io.github.darkryh.katalyst.scheduler.aot

import io.github.darkryh.katalyst.core.di.KatalystContainer
import io.github.darkryh.katalyst.di.aot.AotMethodSites
import io.github.darkryh.katalyst.discovery.model.SchedulerBytecode
import org.objectweb.asm.Type
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SchedulerSitesTest {
    @Test
    fun `dispatch verifies and routes boundary sites in a corpus beyond the single switch JVM limit`() {
        val fixture = ShardReceiver()
        val descriptor = "(Lkotlin/coroutines/Continuation;)Ljava/lang/Object;"
        val site = SchedulerSites.Call(
            SchedulerBytecode.MethodRef(Type.getInternalName(fixture.javaClass), "site", descriptor),
            ownerInterface = false, static = false, direct = true,
        )
        val sites = SchedulerSites()
        repeat(6_000) { sites.add(site, suspend = true, emptyList(), "shard fixture") }
        val classes = sites.finish()
        assertTrue(classes.size > 2)

        val loader = object : ClassLoader(javaClass.classLoader) {
            override fun findClass(name: String): Class<*> {
                val bytes = classes[name.replace('.', '/')] ?: throw ClassNotFoundException(name)
                return defineClass(name, bytes, 0, bytes.size)
            }
        }
        val dispatcher = loader.loadClass(SchedulerSites.CLASS).getDeclaredConstructor().newInstance() as AotMethodSites
        val continuation = object : Continuation<Any?> {
            override val context = EmptyCoroutineContext
            override fun resumeWith(result: Result<Any?>) = Unit
        }
        for (boundary in listOf(0, 127, 128, 5_999)) {
            assertEquals("site", dispatcher.invoke(boundary, fixture, EmptyContainer, continuation))
        }
        for (invalid in listOf(-1, 6_000, Int.MAX_VALUE)) {
            assertFailsWith<IllegalStateException> { dispatcher.invoke(invalid, fixture, EmptyContainer, continuation) }
        }
    }

    class ShardReceiver {
        suspend fun site(): Any? = "site"
    }

    private object EmptyContainer : KatalystContainer {
        override fun <T : Any> get(type: KClass<T>, qualifier: String?): T = error("unexpected lookup")
        override fun <T : Any> getOrNull(type: KClass<T>, qualifier: String?): T? = null
        override fun <T : Any> getAll(type: KClass<T>): List<T> = emptyList()
        override fun contains(type: KClass<*>, qualifier: String?): Boolean = false
    }
}
