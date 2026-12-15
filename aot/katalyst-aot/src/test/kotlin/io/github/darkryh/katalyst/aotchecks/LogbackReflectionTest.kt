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
    fun `Jansi console streams are registered only for enabled or configurable console appenders`() {
        fun streams(value: String) = metadata("logback.xml" to """
            <configuration>
                <appender name="A" class="ch.qos.logback.core.ConsoleAppender">
                    <withJansi>$value</withJansi>
                </appender>
            </configuration>
        """).methods()["org.fusesource.jansi.AnsiConsole"].orEmpty()

        assertEquals(emptySet(), streams("false"))
        assertEquals(setOf("out", "err"), streams("true"))
        assertEquals(setOf("out", "err"), streams("\${COLOR:-false}"))
    }

    @Test
    fun `SLF4J can instantiate Logback before the XML configurator is reached even without XML`() {
        val metadata = metadata()
        val provider = metadata.getValue("reflection").jsonArray.map { it.jsonObject }
            .single { it["type"]?.jsonPrimitive?.content == "ch.qos.logback.classic.spi.LogbackServiceProvider" }
        assertFalse("condition" in provider)
        val constructor = provider.getValue("methods").jsonArray.single().jsonObject
        assertEquals("<init>", constructor.getValue("name").jsonPrimitive.content)
        assertEquals(0, constructor.getValue("parameterTypes").jsonArray.size)
        assertEquals("META-INF/services/org.slf4j.spi.SLF4JServiceProvider",
            metadata.getValue("resources").jsonArray.first().jsonObject.getValue("glob").jsonPrimitive.content)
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
    fun `configuration is available when Logback looks for it before creating the XML configurator`() {
        val generated = metadata("logback-test.xml" to "<configuration/>")
        val xml = generated.getValue("resources").jsonArray.map { it.jsonObject }
            .single { it["glob"]?.jsonPrimitive?.content == "logback-test.xml" }
        assertEquals("ch.qos.logback.core.util.Loader", xml.getValue("condition").jsonObject.getValue("typeReached").jsonPrimitive.content)
        val methods = generated.methods()
        assertEquals(setOf("<init>"), methods["ch.qos.logback.classic.util.DefaultJoranConfigurator"])
        assertEquals(setOf("<init>"), metadata().methods()["ch.qos.logback.classic.BasicConfigurator"])
    }

    @Test
    fun `included files are followed and packaged`() {
        val metadata = metadata(
            "logback.xml" to """<configuration><include resource="parts/console.xml"/><include resource="absent.xml"/></configuration>""",
            "parts/console.xml" to """<included><appender name="C" class="ch.qos.logback.core.ConsoleAppender"/></included>""",
        )
        assertEquals(setOf("<init>"), metadata.methods()["ch.qos.logback.core.ConsoleAppender"])
        assertEquals(listOf("META-INF/services/org.slf4j.spi.SLF4JServiceProvider", "logback-test.xml", "logback.xml", "parts/console.xml"),
            metadata.getValue("resources").jsonArray.map { it.jsonObject.getValue("glob").jsonPrimitive.content })
    }

    @Test
    fun `a missing or broken configuration adds no components`() {
        assertEquals(metadata().methods(), metadata("logback.xml" to "<configuration><appender").methods())
    }

    @Test
    fun `a classpath without Logback needs no Logback metadata`() {
        ClassFiles(emptyList(), emptyList(), Runtime.version().feature()).use { files ->
            val reflection = NativeReflection(files)
            LogbackReflection(files, reflection) { error("Unexpected lookup of $it") }.register()
            assertEquals("""{"reflection":[]}""", reflection.json())
        }
    }
}
