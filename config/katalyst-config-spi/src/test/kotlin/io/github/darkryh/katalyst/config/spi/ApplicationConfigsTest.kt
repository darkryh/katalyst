package io.github.darkryh.katalyst.config.spi

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ApplicationConfigsTest {
    @Test
    fun `keys and values are kept verbatim`() {
        val config = applicationConfigOf(
            mapOf("a" to mapOf("k=v" to "x=y", "text" to " two\nlines ", "blank" to "", "absent" to null)),
        )

        assertEquals("x=y", config.property("a.k=v").getString())
        assertEquals(" two\nlines ", config.property("a.text").getString())
        assertEquals("", config.property("a.blank").getString())
        assertNull(config.propertyOrNull("a.absent"))
    }

    @Test
    fun `lists become Ktor lists and lists of objects are readable`() {
        val config = applicationConfigOf(
            mapOf(
                "tags" to listOf("x", 2),
                "items" to listOf(mapOf("name" to "one"), mapOf("name" to "two")),
                "none" to emptyList<String>(),
            ),
        )

        assertEquals(listOf("x", "2"), config.property("tags").getList())
        assertEquals(listOf("one", "two"), config.configList("items").map { it.property("name").getString() })
        assertEquals(emptyList(), config.configList("none"))
    }
}
