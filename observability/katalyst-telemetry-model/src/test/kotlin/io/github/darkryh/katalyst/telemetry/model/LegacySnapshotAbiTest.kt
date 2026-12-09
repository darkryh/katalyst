package io.github.darkryh.katalyst.telemetry.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LegacySnapshotAbiTest {
    @Test
    fun `compiled ConfigEntry constructor and copy descriptors still resolve`() {
        val model = ConfigEntry::class.java
        val text = String::class.java
        val boolean = Boolean::class.javaPrimitiveType!!
        val mask = Int::class.javaPrimitiveType!!
        val marker = Class.forName("kotlin.jvm.internal.DefaultConstructorMarker")
        val signature = arrayOf(text, text, text, boolean)

        val entry = model.getConstructor(*signature).newInstance("key", "value", null, false)
        assertFalse(entry.unset)
        val withDefaults = model.getConstructor(*signature, mask, marker)
            .newInstance("key", "value", null, false, 12, null)
        assertEquals(entry, withDefaults)
        val original = entry.copy(unset = true)
        val explicit = model.getMethod("copy", *signature).invoke(original, "new", "value", null, false) as ConfigEntry
        assertEquals("new", explicit.key)
        val def = model.getMethod("copy\$default", model, *signature, mask, Any::class.java)
            .invoke(null, original, null, "changed", null, false, 13, null) as ConfigEntry
        assertEquals("changed", def.maskedValue)
        assertTrue(def.unset)
    }

    @Test
    fun `compiled MigrationSnapshot constructor and copy descriptors still resolve`() {
        val model = MigrationSnapshot::class.java
        val text = String::class.java
        val boolean = Boolean::class.javaPrimitiveType!!
        val int = Int::class.javaPrimitiveType!!
        val marker = Class.forName("kotlin.jvm.internal.DefaultConstructorMarker")
        val signature = arrayOf(
            List::class.java, Map::class.java, text, java.lang.Long::class.java, List::class.java,
            int, boolean, text, boolean, boolean, List::class.java,
        )
        val defaults = arrayOf<Any?>(null, null, null, null, null, 0, false, null, false, false, null)
        val original = MigrationSnapshot(schemaDriftChecked = true)
        val explicit = model.getConstructor(*signature)
            .newInstance(emptyList<Any>(), emptyMap<Any, Any>(), null, null, emptyList<Any>(), 0, true, null, true, true, emptyList<Any>())
        assertEquals(MigrationSnapshot(), explicit)
        val constructed = model.getConstructor(*signature, int, marker)
            .newInstance(*defaults, (1 shl 11) - 1, null)
        assertEquals(MigrationSnapshot(), constructed)
        model.getMethod("copy", *signature)
        val copy = model.getMethod("copy\$default", model, *signature, int, Any::class.java)
            .invoke(null, original, *defaults, (1 shl 11) - 1, null) as MigrationSnapshot
        assertEquals(original, copy)
    }
}
