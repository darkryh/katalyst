package io.github.darkryh.katalyst.discovery.model

import kotlin.test.Test
import kotlin.test.assertFailsWith

class NativeStampTest {
    @Test
    fun `stamp binds one plan and verified classpath`() {
        val plan = "production".toByteArray()
        val stamp = NativeStamp.create(plan, ByteArray(32))
        NativeStamp.requireVerified(plan, stamp)
        for (invalid in listOf(null, byteArrayOf(), stamp + 0, stamp.reversedArray(),
            stamp.copyOf().apply { this[0]++ })) {
            assertFailsWith<IllegalStateException> { NativeStamp.requireVerified(plan, invalid) }
        }
        assertFailsWith<IllegalStateException> { NativeStamp.requireVerified(plan + 1, stamp) }
    }
}
