package io.github.darkryh.katalyst.aotchecks

import ch.qos.logback.classic.AsyncAppender
import ch.qos.logback.classic.encoder.PatternLayoutEncoder
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import ch.qos.logback.core.FileAppender
import ch.qos.logback.core.encoder.LayoutWrappingEncoder
import ch.qos.logback.core.rolling.RollingFileAppender
import ch.qos.logback.core.rolling.SizeAndTimeBasedRollingPolicy
import ch.qos.logback.core.rolling.TimeBasedRollingPolicy
import ch.qos.logback.core.util.FileSize
import io.github.darkryh.katalyst.aot.ClassFiles
import io.github.darkryh.katalyst.aot.LogbackReflection
import io.github.darkryh.katalyst.aot.NativeReflection
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class Endpoint { var url = "" }
class EndpointAppender : AppenderBase<ILoggingEvent>() {
    var endpoint: Endpoint? = null
    var untouched = 0
    override fun append(event: ILoggingEvent) = Unit
}

class LogbackReflectionTest {
    private fun metadata(vararg resources: Pair<String, String>): JsonObject {
        val contents = resources.toMap()
        val classpath = System.getProperty("java.class.path").split(File.pathSeparator).map(::File).filter(File::exists)
        return ClassFiles(emptyList(), classpath, Runtime.version().feature()).use { files ->
            val reflection = NativeReflection(files)
            LogbackReflection(files, reflection) { contents[it]?.byteInputStream() }.register()
            Json.parseToJsonElement(reflection.json()).jsonObject
        }
    }

    private fun JsonObject.methods() = getValue("reflection").jsonArray.map { it.jsonObject }.associate { entry ->
        entry.getValue("type").jsonPrimitive.content to
            entry["methods"]?.jsonArray.orEmpty().map { it.jsonObject.getValue("name").jsonPrimitive.content }.toSet()
    }

    @Test
    fun `only the named components and the setters in use are registered`() {
        val methods = metadata("logback.xml" to """
            <configuration>
                <import class="ch.qos.logback.core.rolling.SizeAndTimeBasedRollingPolicy"/>
                <appender name="A" class="ch.qos.logback.core.rolling.RollingFileAppender">
                    <file>a.log</file>
                    <rollingPolicy class="SizeAndTimeBasedRollingPolicy">
                        <maxFileSize>1MB</maxFileSize><maxHistory>3</maxHistory>
                    </rollingPolicy>
                    <encoder><pattern>%msg</pattern></encoder>
                </appender>
                <appender name="B" class="${AsyncAppender::class.java.name}"><queueSize>5</queueSize><appender-ref ref="A"/></appender>
                <appender name="C" class="${EndpointAppender::class.java.name}"><endpoint><url>x</url></endpoint></appender>
                <root level="INFO"><appender-ref ref="B"/></root>
            </configuration>
        """).methods()
        assertEquals(setOf("<init>", "setFile", "setRollingPolicy"), methods[RollingFileAppender::class.java.name])
        // setFile is overridden, and Logback calls the method of the concrete class.
        assertEquals(setOf("setFile"), methods[FileAppender::class.java.name])
        assertEquals(setOf("<init>", "setMaxFileSize"), methods[SizeAndTimeBasedRollingPolicy::class.java.name])
        assertContains(methods.getValue(TimeBasedRollingPolicy::class.java.name), "setMaxHistory")
        assertContains(methods.getValue(FileSize::class.java.name), "valueOf")
        assertEquals(setOf("<init>"), methods[PatternLayoutEncoder::class.java.name])
        assertContains(methods.getValue(LayoutWrappingEncoder::class.java.name), "setParent")
        assertEquals(setOf("<init>", "setEndpoint"), methods[EndpointAppender::class.java.name])
        assertEquals(setOf("<init>", "setUrl"), methods[Endpoint::class.java.name])
    }

    @Test
    fun `included files are followed and packaged`() {
        val metadata = metadata(
            "logback.xml" to """<configuration><include resource="parts/console.xml"/><include resource="absent.xml"/></configuration>""",
            "parts/console.xml" to """<included><appender name="C" class="ch.qos.logback.core.ConsoleAppender"/></included>""",
        )
        assertEquals(setOf("<init>"), metadata.methods()["ch.qos.logback.core.ConsoleAppender"])
        assertEquals(listOf("logback.xml", "parts/console.xml"),
            metadata.getValue("resources").jsonArray.map { it.jsonObject.getValue("glob").jsonPrimitive.content })
    }

    @Test
    fun `a missing or broken configuration registers nothing`() {
        assertFalse("resources" in metadata())
        assertEquals(emptyMap(), metadata("logback.xml" to "<configuration><appender").methods())
    }
}
