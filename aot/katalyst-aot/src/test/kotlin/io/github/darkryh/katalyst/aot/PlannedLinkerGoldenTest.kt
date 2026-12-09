package io.github.darkryh.katalyst.aot

import io.github.darkryh.katalyst.di.aot.PlannedDiscoverySnapshot
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import io.github.darkryh.katalyst.golden.assertPlannedDiscovery
import org.junit.jupiter.api.io.TempDir
import java.io.DataInputStream
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/** The linker's own fixtures, linked in-process, must decide what the legacy discovery golden recorded. */
class PlannedLinkerGoldenTest {
    @TempDir
    lateinit var work: File

    private val root = "io.github.darkryh.katalyst.aot"
    private fun classes() = File(javaClass.protectionDomain.codeSource.location.toURI())
    private fun runtime() = System.getProperty("java.class.path").split(File.pathSeparator).map(::File)
        .filter { it.exists() && it.canonicalFile != classes().canonicalFile }

    private fun link(name: String, scope: String): File = work.resolve(name).also { output ->
        KatalystAotCompiler.generate(
            listOf(classes()), runtime(), Runtime.version().feature(), output, work.resolve("$name.json"),
            rootsOverride = listOf(scope), mainClass = "example.Main",
        )
    }

    private fun snapshot(name: String, scope: String): String {
        val output = link(name, scope)
        val data = output.resolve(PlanFormat.RESOURCE).inputStream().buffered().use { PlanFormat.read(DataInputStream(it)) }
        return PlannedDiscoverySnapshot.capture(data, javaClass.classLoader)
    }

    @Test
    fun `fixture packages that link decide what their golden recorded`() {
        val scopes = listOf("$root.relink.one", "$root.relink.two")
        assertPlannedDiscovery(
            "linker-fixture-discovery",
            scopes.withIndex().joinToString(separator = "") { (index, scope) -> snapshot("scope$index", scope) },
            scopes.toSet(),
            // These fixtures were frozen in the earlier discovery's hash order; a plan lists classes by path.
            discoveryOrder = false,
        )
    }

    @Test
    fun `a scope holding a configuration the linker cannot call is a build error naming it`() {
        // The legacy golden lists this type as discovered; the linker now refuses it instead of binding reflectively.
        for (scope in listOf(root, "$root.configfixtures")) {
            val failure = runCatching { link("rejected", scope) }.exceptionOrNull()
            val message = generateSequence(failure) { it.cause }.mapNotNull { it.message }.joinToString(" | ")
            assertTrue(
                "Cannot link configuration $root.configfixtures.PrivateClassConfig" in message,
                "scope $scope: $message",
            )
        }
    }
}
