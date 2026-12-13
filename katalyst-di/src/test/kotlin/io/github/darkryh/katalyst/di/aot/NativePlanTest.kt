package io.github.darkryh.katalyst.di.aot

import io.github.darkryh.katalyst.discovery.model.ClasspathSeal
import io.github.darkryh.katalyst.discovery.model.DiscoveryRules
import io.github.darkryh.katalyst.discovery.model.NativeStamp
import io.github.darkryh.katalyst.discovery.model.PlanData
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.InputStream
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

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
    fun `missing and mismatched receipts prevent native boot`() {
        for (stamp in listOf(null, NativeStamp.create(bytes + 1, ByteArray(32)))) {
            val failure = assertFailsWith<IllegalStateException> {
                LoadedPlan.loadNative(Image(bytes, stamp), plan.roots, true)
            }
            assertContains(failure.message.orEmpty(), "nativeCompile")
        }
    }
}
