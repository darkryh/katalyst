package io.github.darkryh.katalyst.aotchecks

import io.github.darkryh.katalyst.aot.PlatformClasses
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class PlatformClassesTest {
    @Test
    fun `platform facts come from the selected runtime image`() {
        val home = File(System.getProperty("java.home"))
        val feature = Runtime.version().feature()
        PlatformClasses(home, feature).use { platform ->
            val classPath = "java/net/http/HttpClient.class"
            val expected = ClassLoader.getPlatformClassLoader().getResourceAsStream(classPath)!!.use { it.readBytes() }
            assertContentEquals(expected, assertNotNull(platform.bytes(classPath)))
            assertNull(platform.bytes("katalyst/nonexistent/Fixture.class"))
        }
        assertContains(assertFailsWith<IllegalArgumentException> {
            PlatformClasses(home, feature + 1)
        }.message.orEmpty(), "has feature $feature, expected ${feature + 1}")
    }
}
