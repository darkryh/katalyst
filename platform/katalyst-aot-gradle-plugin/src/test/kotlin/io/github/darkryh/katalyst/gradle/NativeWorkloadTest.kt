package io.github.darkryh.katalyst.gradle

import org.gradle.testfixtures.ProjectBuilder
import java.io.File
import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class NativeWorkloadTest {
    @Test
    fun `a failed driver stops the server and removes stale results`() {
        val project = ProjectBuilder.builder().build()
        val port = ServerSocket(0).use { it.localPort }
        val java = File(System.getProperty("java.home"), "bin/java")
        val server = project.file("Server.java")
        server.writeText("""
            import com.sun.net.httpserver.HttpServer;
            import java.net.InetSocketAddress;
            class Server {
                public static void main(String[] args) throws Exception {
                    if (args.length > 0) System.exit(3);
                    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", $port), 0);
                    server.createContext("/", exchange -> {
                        exchange.sendResponseHeaders(200, -1);
                        exchange.close();
                    });
                    server.start();
                }
            }
        """.trimIndent())
        val launch = project.objects.newInstance(NativeWorkload::class.java).apply {
            readinessUrl.set("http://127.0.0.1:$port/ready")
            workingDirectory.set(project.projectDir)
            command.set(listOf(java.absolutePath, server.absolutePath, "driver"))
        }
        val result = project.file("old.json").apply { writeText("stale") }
        val task = project.tasks.register("testWorkload", NativeWorkloadTask::class.java).get().apply {
            executable.set(java)
            runtimeArgs.set(listOf(server.absolutePath))
            workload.set(launch)
            measure.set(false)
            report.set(result)
        }
        val failure = assertFailsWith<IllegalStateException> { task.runWorkload() }
        assertContains(failure.message.orEmpty(), "Workload command failed with exit")
        assertFalse(result.exists())
        ServerSocket(port).close()
    }
}
