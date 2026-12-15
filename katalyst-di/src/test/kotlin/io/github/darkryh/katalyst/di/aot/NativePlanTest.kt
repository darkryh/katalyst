package io.github.darkryh.katalyst.di.aot

import io.github.darkryh.katalyst.discovery.model.ClasspathSeal
import io.github.darkryh.katalyst.discovery.model.DiscoveryRules
import io.github.darkryh.katalyst.discovery.model.NativeStamp
import io.github.darkryh.katalyst.discovery.model.PlanData
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.lang.reflect.InvocationTargetException
import java.net.URLClassLoader
import java.nio.file.Files
import java.util.Collections
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class NativePlanTest {
    private val plan = PlanData(
        listOf("fixture.app"), 25, ClasspathSeal("", emptyList()),
        DiscoveryRules.categories.associate { it.id to emptyList() },
        emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), mainClass = "fixture.app.MainKt",
    )

    private val bytes = ByteArrayOutputStream().apply { PlanFormat.write(DataOutputStream(this), plan) }.toByteArray()

    private class Image(val bytes: ByteArray, val stamp: ByteArray?) : ClassLoader(null) {
        var reads = 0

        override fun getResourceAsStream(name: String): InputStream? = when (name) {
            PlanFormat.RESOURCE -> bytes.inputStream().also { reads++ }
            NativeStamp.RESOURCE -> stamp?.inputStream()
            else -> error("Unexpected native lookup: $name")
        }
    }

    @Test
    fun `native boot needs only the stamped plan and still checks roots and format`() {
        val image = Image(bytes, NativeStamp.create(bytes, ByteArray(32)))
        try {
            val selected = LoadedPlan.loadNative(image, plan.roots, true)
            assertEquals(1, image.reads)
            assertEquals(plan, selected.data)
            assertEquals("app", BootstrapInventory.applicationName())
            val error = assertFailsWith<IllegalStateException> { LoadedPlan.loadNative(image, emptyList(), true) }
            assertContains(error.message.orEmpty(), "scanPackages mismatch")
            val invalid = bytes.copyOf().apply { this[0]++ }
            assertFailsWith<IllegalArgumentException> {
                LoadedPlan.loadNative(Image(invalid, NativeStamp.create(invalid, ByteArray(32))), plan.roots, true)
            }
        } finally {
            BootstrapInventory.reset()
        }
    }

    @Test
    fun `native boot allows no SLF4J provider`() = bootWithProvider(null)

    @Test
    fun `native boot allows an explicit no-op provider`() = bootWithProvider("org.slf4j.helpers.NOP_FallbackServiceProvider")

    @Test
    fun `native boot rejects an advertised provider missing from the image`() {
        val error = assertFailsWith<InvocationTargetException> { bootWithProvider("fixture.MissingProvider") }
        assertContains(error.targetException.message.orEmpty(), "fixture.MissingProvider")
        val second = assertFailsWith<InvocationTargetException> {
            bootWithProvider("org.slf4j.helpers.NOP_FallbackServiceProvider\nfixture.MissingProvider")
        }
        assertContains(second.targetException.message.orEmpty(), "fixture.MissingProvider")
    }

    private fun bootWithProvider(provider: String?) {
        val urls = System.getProperty("java.class.path").split(File.pathSeparator).map { File(it).toURI().toURL() }
        // Each image has its own SLF4J static state. Give ServiceLoader exactly the provider list under test.
        val descriptor = provider?.let { Files.createTempFile("provider", ".txt").toFile().apply { writeText(it) } }
        try {
            val isolated = object : URLClassLoader(urls.toTypedArray(), ClassLoader.getPlatformClassLoader()) {
                override fun getResources(name: String) =
                    if (name == "META-INF/services/org.slf4j.spi.SLF4JServiceProvider") {
                        Collections.enumeration(listOfNotNull(descriptor?.toURI()?.toURL()))
                    } else super.getResources(name)
            }
            isolated.use {
                val fixture = it.loadClass(javaClass.name)
                fixture.getMethod("boot").invoke(fixture.getConstructor().newInstance())
            }
        } finally {
            descriptor?.delete()
        }
    }

    fun boot() {
        LoadedPlan.loadNative(Image(bytes, NativeStamp.create(bytes, ByteArray(32))), plan.roots, true)
    }

    @Test
    fun `native boot supplies the properties that the JDK needs to draw text and keeps explicit ones`() {
        val absent = Properties().also(LoadedPlan::prepareText)
        assertEquals(setOf<Any>("java.home", "sun.font.layout.ffm"), absent.keys)
        // Without this directory the JDK does not ask fontconfig for the fonts of the system.
        assertTrue(File(absent.getProperty("java.home"), "lib").isDirectory)
        val explicit = Properties().apply {
            setProperty("java.home", "/jdk")
            setProperty("sun.font.layout.ffm", "true")
        }
        assertEquals(explicit.toMap(), (explicit.clone() as Properties).also(LoadedPlan::prepareText).toMap())
        val previous = System.clearProperty("sun.font.layout.ffm")
        try {
            boot()
            assertEquals("false", System.getProperty("sun.font.layout.ffm"))
        } finally {
            BootstrapInventory.reset()
            if (previous == null) System.clearProperty("sun.font.layout.ffm") else System.setProperty("sun.font.layout.ffm", previous)
        }
    }

    @Test
    fun `missing and mismatched receipts prevent native boot`() {
        for (stamp in listOf(null, NativeStamp.create(bytes + 1, ByteArray(32)))) {
            val failure = assertFailsWith<IllegalStateException> {
                LoadedPlan.loadNative(Image(bytes, stamp), plan.roots, true)
            }
            assertContains(failure.message.orEmpty(), "nativeCompile")
        }
    }
}
