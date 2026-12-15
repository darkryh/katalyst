package io.github.darkryh.katalyst.gradle

import com.sun.net.httpserver.HttpServer
import org.gradle.api.GradleException
import org.gradle.testfixtures.ProjectBuilder
import java.net.InetSocketAddress
import java.net.http.HttpClient
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class NativeValidationTest {
    @Test
    fun `only local readiness endpoints with explicit ports are accepted`() {
        assertEquals(8090, localEndpoint("http://[::1]:8090/ready").port)
        for (url in listOf("http://localhost", "http://a@localhost:80", "http://example.org:90", "file:///tmp")) {
            assertFailsWith<IllegalArgumentException> { localEndpoint(url) }
        }
    }

    @Test
    fun `nearest rank includes the 99th sample and rounds up`() {
        val samples = LongArray(101) { (it + 1) * 1_000_000L }
        assertEquals(99.0, percentile(samples.copyOf(100), 99))
        assertEquals(100.0, percentile(samples, 99))
    }

    @Test
    fun `reject empty malformed and unsampled profiles`() {
        val file = Files.createTempFile("invalid", ".iprof").toFile()
        try {
            for (record in listOf("{}", """{"ctx":"1:0","records":[]}""", """{"ctx":"1:0","records":[0]}""")) {
                file.writeText("""{"version":"1","types":[{"id":0,"name":"x"}],"methods":[{"id":1,"name":"f"}],"callCountProfiles":[$record]}""")
                assertFailsWith<GradleException> { validateProfile(file) }
            }
            file.writeText("""{"version":"1","types":[""")
            assertFailsWith<GradleException> { validateProfile(file) }
        } finally {
            file.delete()
        }
    }

    @Test
    fun `slow responses fail the budget and HTTP errors cannot pass`() {
        val project = ProjectBuilder.builder().build()
        val settings = project.objects.newInstance(NativeLatency::class.java).apply {
            path.set("/slow")
            requestsPerSecond.set(100)
            durationSeconds.set(1)
            warmupSeconds.set(0)
            concurrency.set(100)
            maxP99Millis.set(1)
        }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/slow") { exchange ->
            Thread.sleep(3)
            exchange.sendResponseHeaders(204, -1)
            exchange.close()
        }
        server.start()
        try {
            HttpClient.newHttpClient().use { client ->
                val origin = "http://127.0.0.1:${server.address.port}"
                val report = project.file("slow.json")
                assertFailsWith<IllegalStateException> { LatencyProbe(settings, origin).run(client, report) }
                assertContains(report.readText(), """"passed":false""")
                settings.path.set("/missing")
                val error = assertFailsWith<IllegalStateException> { LatencyProbe(settings, origin).run(client, report) }
                assertContains(error.message.orEmpty(), "HTTP 404")
                settings.path.set("//remote")
                assertFailsWith<IllegalArgumentException> { LatencyProbe(settings, origin) }
            }
        } finally {
            server.stop(0)
        }
    }
}
