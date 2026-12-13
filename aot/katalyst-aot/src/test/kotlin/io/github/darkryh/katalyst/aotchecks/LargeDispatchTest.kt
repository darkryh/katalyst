package io.github.darkryh.katalyst.aotchecks

import io.github.darkryh.katalyst.aot.CallSiteEmitter
import io.github.darkryh.katalyst.aot.internalName
import io.github.darkryh.katalyst.core.di.KatalystContainer
import io.github.darkryh.katalyst.di.aot.AotCallSites
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.reflect.Proxy
import java.net.URLClassLoader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class LargeDispatchTest {
    @TempDir
    lateinit var output: File

    @Test
    fun `large constructor and route tables dispatch correctly at shard boundaries`() {
        val count = 9_000 // A single JVM method cannot hold this many constructor or route cases.
        val emitter = CallSiteEmitter(output)
        val target = DispatchFixture::class.java.name.internalName()
        repeat(count) { index ->
            val type = if (index % 2 == 0) DispatchEven::class.java else DispatchOdd::class.java
            assertEquals(index, emitter.constructor(type.name.internalName(), "()V", null, emptyList(), index == 256))
            assertEquals(index, emitter.route(target, if (index % 2 == 0) "even" else "odd", "(Ljava/lang/StringBuilder;)V"))
        }
        emitter.finish()
        val container = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(KatalystContainer::class.java)) { _, _, _ ->
            error("zero-argument sites do not query the container")
        } as KatalystContainer
        URLClassLoader(arrayOf(output.toURI().toURL()), javaClass.classLoader).use { loader ->
            val sites = loader.loadClass(PlanFormat.CALL_SITES).asSubclass(AotCallSites::class.java).getConstructor().newInstance()
            for (index in listOf(0, 1, 255, 256, 257, 511, 512, count - 2, count - 1)) {
                if (index % 2 == 0) assertIs<DispatchEven>(sites.create(index, container))
                else assertIs<DispatchOdd>(sites.create(index, container))
                val receiver = StringBuilder()
                sites.install(index, receiver, container)
                assertEquals(if (index % 2 == 0) "even" else "odd", receiver.toString())
            }
            for (invalid in listOf(-257, -1, count, count + 256)) {
                assertFailsWith<IllegalStateException> { sites.create(invalid, container) }
                assertFailsWith<IllegalStateException> { sites.install(invalid, StringBuilder(), container) }
            }
        }
    }
}

class DispatchEven
class DispatchOdd

object DispatchFixture {
    @JvmStatic
    fun even(receiver: StringBuilder) { receiver.append("even") }

    @JvmStatic
    fun odd(receiver: StringBuilder) { receiver.append("odd") }
}
