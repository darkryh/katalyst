package io.github.darkryh.katalyst.database

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.util.PropertyElf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

class NativeMetadataTest {
    @Test
    fun `the registered HikariConfig getters are the ones HikariCP reads`() {
        val resource = "/META-INF/native-image/io.github.darkryh.katalyst/katalyst-persistence/reachability-metadata.json"
        val getters = Json.parseToJsonElement(checkNotNull(javaClass.getResource(resource)).readText())
            .jsonObject.getValue("reflection").jsonArray.map { it.jsonObject }
            .single { it.getValue("type").jsonPrimitive.content == HikariConfig::class.java.name }
            .getValue("methods").jsonArray.map { it.jsonObject.getValue("name").jsonPrimitive.content }
        val properties = getters.map { getter ->
            HikariConfig::class.java.getMethod(getter)
            getter.removePrefix("get").removePrefix("is").replaceFirstChar(Char::lowercase)
        }
        assertEquals(PropertyElf.getPropertyNames(HikariConfig::class.java).sorted(), properties.sorted())
    }
}
