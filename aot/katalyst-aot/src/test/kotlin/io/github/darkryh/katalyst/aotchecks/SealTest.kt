package io.github.darkryh.katalyst.aotchecks

import io.github.darkryh.katalyst.aot.KatalystAotCompiler
import io.github.darkryh.katalyst.aot.RootsMode
import io.github.darkryh.katalyst.di.aot.PlannedDiscoverySnapshot
import io.github.darkryh.katalyst.discovery.model.ArchiveSeal
import io.github.darkryh.katalyst.discovery.model.ClasspathSeal
import io.github.darkryh.katalyst.discovery.model.GenerationManifest
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import io.github.darkryh.katalyst.discovery.model.ViewIndex
import org.junit.jupiter.api.io.TempDir
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.URLClassLoader
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SealTest {
    @TempDir
    lateinit var work: File

    private val feature = Runtime.version().feature()
    private val classes = File(javaClass.protectionDomain.codeSource.location.toURI())
    private val runtime = System.getProperty("java.class.path").split(File.pathSeparatorChar).map(::File)
        .filter { it.isFile && it.extension == "jar" }
    private val callSites = PlanFormat.CALL_SITES.replace('.', '/') + ".class"

    @Test
    fun `a manifest transitive wins in JVM order and its identity relocates with the distribution`() {
        val layout = work.resolve("old").apply { mkdirs() }
        val app = layout.resolve("app").apply { mkdirs() }
        val parent = jar(layout.resolve("parent.jar"), links = "nested/bridge.jar")
        val bridge = jar(layout.resolve("nested/bridge.jar"), links = "winner.jar")
        val winner = jar(layout.resolve("nested/winner.jar"), mapOf("app/S.class" to byteArrayOf(1)), "../parent.jar")
        val explicit = jar(layout.resolve("explicit.jar"), mapOf("app/S.class" to byteArrayOf(2)))
        val linked = ClasspathSeal.link(listOf(app), listOf(parent, explicit, winner), feature)
        assertEquals(listOf(parent, bridge, winner, explicit), linked.dependencies)
        URLClassLoader(arrayOf(parent, explicit, winner).map { it.toURI().toURL() }.toTypedArray(), null).use { loader ->
            assertEquals(1, loader.getResourceAsStream("app/S.class")!!.use { it.read() })
        }
        linked.seal.verify(listOf(app, parent, explicit, winner), app, feature)
        val moved = work.resolve("new")
        assertTrue(layout.renameTo(moved))
        val launch = listOf("app", "parent.jar", "explicit.jar", "nested/winner.jar").map(moved::resolve)
        linked.seal.verify(launch, launch.first(), feature)
        moved.resolve("nested/winner.jar").delete()
        assertContains(assertFailsWith<IllegalStateException> {
            linked.seal.verify(launch.dropLast(1), launch.first(), feature)
        }.message.orEmpty(), "manifest Class-Path target 'winner.jar'")
    }

    @Test
    fun `changed zip metadata rejects insertion even when a dependency previously had no manifest`() {
        val app = work.resolve("app").apply { mkdirs() }
        val parent = jar(work.resolve("parent.jar"))
        val sibling = jar(work.resolve("sibling.jar"))
        val before = ClasspathSeal.link(listOf(app), listOf(parent, sibling), feature)
        before.seal.verify(listOf(app, parent, sibling), app, feature)
        val inserted = jar(work.resolve("inserted.jar"), mapOf("app/Extra.class" to byteArrayOf(1)))
        jar(parent, links = inserted.name)
        val after = ClasspathSeal.link(listOf(app), listOf(parent, sibling), feature)
        assertEquals(listOf(parent, inserted, sibling), after.dependencies)
        assertContains(assertFailsWith<IllegalStateException> {
            before.seal.verify(listOf(app, parent, sibling), app, feature)
        }.message.orEmpty(), "differs from the linked application")
    }

    @Test
    fun `prepared launch checks the manifest closure without changing its explicit inputs`() {
        val app = work.resolve("app").apply { mkdirs() }
        val parent = jar(work.resolve("parent.jar"), links = "transitive.jar")
        val transitive = jar(work.resolve("transitive.jar"))
        val linked = ClasspathSeal.link(listOf(app), listOf(parent), feature)
        val alias = work.resolve("alias.jar")
        Files.createSymbolicLink(alias.toPath(), parent.toPath())
        val inputs = listOf(app, work.resolve("absent-output"), alias, parent)
        val prepared = ClasspathSeal.prepareLaunch(inputs)
        linked.seal.verify(prepared, app, feature)

        jar(transitive, mapOf("app/Extra.class" to byteArrayOf(1)))
        assertContains(assertFailsWith<IllegalStateException> {
            linked.seal.verify(prepared, app, feature)
        }.message.orEmpty(), "transitive.jar")
        assertContains(assertFailsWith<IllegalStateException> {
            ClasspathSeal.prepareLaunch(inputs + work.resolve("missing.jar"))
        }.message.orEmpty(), "classpath input is missing")
    }

    @Test
    fun `unresolved and remote edges are rejected during linking`() {
        val parent = jar(work.resolve("parent.jar"), links = "missing.jar")
        assertContains(assertFailsWith<IllegalStateException> {
            ClasspathSeal.link(emptyList(), listOf(parent), feature)
        }.message.orEmpty(), "missing or has the wrong file type")
        jar(parent, links = "https://example.invalid/remote.jar")
        assertContains(assertFailsWith<IllegalArgumentException> {
            ClasspathSeal.link(emptyList(), listOf(parent), feature)
        }.message.orEmpty(), "unsupported manifest Class-Path")
    }

    @Test
    fun `seal workers consistently report the first failing entry in classpath order`() {
        val app = work.resolve("app").apply { mkdirs() }
        val dependencies = (0 until 64).map { jar(work.resolve("dependency-$it.jar")) }
        val seal = ClasspathSeal.compute(listOf(app), dependencies, feature)
        dependencies[2].writeText("broken archive")
        dependencies[5].writeText("broken archive")
        dependencies[12].writeText("broken archive")
        repeat(16) {
            assertContains(assertFailsWith<IllegalStateException> {
                seal.verify(listOf(app) + dependencies, app, feature)
            }.message.orEmpty(), "dependency-2.jar")
        }
    }

    @Test
    fun `fat packaging rejects a stored class edit with unchanged zip metadata`() {
        val application = work.resolve("app").apply { mkdirs() }
        val path = "fixture/Stored.class"
        val payload = "BEFORE_2A".toByteArray()
        application.resolve(path).apply { parentFile.mkdirs(); writeBytes(payload) }
        // Keep the fixture outside the discovery roots. ZIP qualification compares its exact bytes.
        val output = link("stored", listOf(application), listOf(runtime.first { it.name.startsWith("katalyst-di") }))
        val jar = work.resolve("fat.jar")
        val dependency = runtime.first { it.name.startsWith("katalyst-di") }
        val inputs = java.util.jar.JarFile(dependency).use { dep ->
            dep.entries().asSequence().filter { !it.isDirectory }.associate { it.name to dep.getInputStream(it).readBytes() }
        }
        jar(jar, files(output) + inputs + (path to payload), stored = true)
        assertEquals("sealed", ArchiveSeal.seal(jar, output))
        val original = jar.readBytes()
        val offset = original.indices.first { original.copyOfRange(it, minOf(it + payload.size, original.size)).contentEquals(payload) }
        java.io.RandomAccessFile(jar, "rw").use { file ->
            file.seek(offset.toLong())
            file.write("AFTER__2A".toByteArray())
        }
        assertNull(ArchiveSeal.verify(jar), "fast launch seal still sees the original metadata")
        assertContains(ArchiveSeal.seal(jar, output), "payload does not match its CRC or size")
    }

    @Test
    fun `thin package records manifest edges and rejects a transitive substitution after relocation`() {
        val layout = work.resolve("installation").apply { mkdirs() }
        val app = work.resolve("app").apply { mkdirs() }
        val path = "fixture/Stored.class"
        app.resolve(path).apply { parentFile.mkdirs(); writeBytes(byteArrayOf(7, 8, 9)) }
        val first = jar(layout.resolve("first.jar"), links = "transitive.jar")
        val transitive = jar(layout.resolve("transitive.jar"))
        val dependencies = listOf(first) + runtime
        val output = link("qualified", listOf(app), dependencies)
        runtime.forEach { it.copyTo(layout.resolve(it.name)) }
        val launcher = jar(layout.resolve("app.jar"), files(output) + files(app),
            (listOf(first) + runtime).joinToString(" ") { it.name })
        assertEquals("sealed", ArchiveSeal.sealThin(launcher, output))
        val moved = work.resolve("moved")
        assertTrue(layout.renameTo(moved))
        val movedJar = moved.resolve(launcher.name)
        val data = output.resolve(PlanFormat.RESOURCE).inputStream().buffered().use {
            PlanFormat.read(java.io.DataInputStream(it))
        }
        data.classpath.verify(listOf(movedJar), movedJar, feature)
        jar(moved.resolve(transitive.name), mapOf("fixture/S.class" to byteArrayOf(23)))
        assertContains(assertFailsWith<IllegalStateException> {
            data.classpath.verify(listOf(movedJar), movedJar, feature)
        }.message.orEmpty(), "transitive.jar")
    }

    @Test
    fun `boot rejects a mixed generation a shadowed class and an unexpected launch JVM`() {
        val output = link("main")
        val launch = listOf(output, classes) + runtime
        val success = launch(launch)
        assertEquals(0, success.first, success.second)

        val wrongJdk = link("wrong-jdk", javaVersion = feature + 1)
        val mismatch = launch(listOf(wrongJdk, classes) + runtime)
        assertNotEquals(0, mismatch.first)
        assertContains(mismatch.second, "JVM feature version $feature differs from plan version ${feature + 1}")

        val shadow = work.resolve("shadow").apply { mkdirs() }
        output.resolve(callSites).copyTo(shadow.resolve(callSites))
        val wrongOrigin = launch(listOf(shadow) + launch)
        assertNotEquals(0, wrongOrigin.first)
        assertContains(wrongOrigin.second, "outside the plan origin")

        // Same ordinary inputs, but a different generation has a different plan payload.
        wrongJdk.resolve(PlanFormat.RESOURCE).copyTo(output.resolve(PlanFormat.RESOURCE), overwrite = true)
        val mixed = launch(launch)
        assertNotEquals(0, mixed.first)
        assertContains(mixed.second, "differs from its manifest")
    }

    @Test
    fun `generation rejects a stale ABI and changed generated dispatcher or test index`() {
        val output = link("coverage", test = true)
        fun verify() = URLClassLoader(arrayOf(output.toURI().toURL()), null).use { loader ->
            GenerationManifest.load(loader, loader.getResource(PlanFormat.RESOURCE)!!)
        }
        assertTrue(verify().data.testPlan)
        val manifest = output.resolve(GenerationManifest.RESOURCE)
        val original = manifest.readBytes()
        manifest.writeBytes(original.clone().also { ByteBuffer.wrap(it).putInt(4, PlanFormat.GENERATED_ABI + 1) })
        assertContains(assertFailsWith<IllegalArgumentException> { verify() }.message.orEmpty(), "generated AOT ABI version")
        manifest.writeBytes(original)
        for (name in listOf(callSites, ViewIndex.RESOURCE)) {
            val resource = output.resolve(name)
            val bytes = resource.readBytes()
            resource.writeBytes(bytes.clone().also { it[it.lastIndex] = (it.last() + 1).toByte() })
            assertContains(assertFailsWith<IllegalStateException> { verify() }.message.orEmpty(), "$name differs from its manifest")
            resource.writeBytes(bytes)
        }
    }

    @Test
    fun `parallel decode still reports a plan digest mismatch before a structural error`() {
        val output = link("large")
        val resource = output.resolve(PlanFormat.RESOURCE)
        val plan = DataInputStream(resource.inputStream().buffered()).use(PlanFormat::read)
        DataOutputStream(resource.outputStream().buffered()).use {
            PlanFormat.write(it, plan.copy(sections = plan.sections + ("large" to ByteArray(128 * 1024))))
        }
        output.resolve(GenerationManifest.RESOURCE).delete()
        GenerationManifest.write(output)
        fun verify() = URLClassLoader(arrayOf(output.toURI().toURL()), null).use { loader ->
            GenerationManifest.load(loader, checkNotNull(loader.getResource(PlanFormat.RESOURCE)), parallel = true)
        }
        assertEquals(128 * 1024, verify().data.sections.getValue("large").size)

        resource.writeBytes(resource.readBytes().also { ByteBuffer.wrap(it).putInt(0, -1) })
        assertContains(assertFailsWith<IllegalStateException> { verify() }.message.orEmpty(), "differs from its manifest")
    }

    @Test
    fun `linker reserves generated paths across every input origin`() {
        val dependency = jar(work.resolve("mispackaged.jar"), mapOf(callSites to byteArrayOf(1)))
        assertContains(assertFailsWith<IllegalStateException> {
            link("reserved", dependencies = listOf(dependency) + runtime)
        }.message.orEmpty(), "reserved generated entry")
    }

    private fun link(
        name: String, application: List<File> = listOf(classes), dependencies: List<File> = runtime,
        javaVersion: Int = feature, test: Boolean = false,
    ): File = work.resolve("$name-plan").also {
        KatalystAotCompiler.generate(application, dependencies, javaVersion, it, work.resolve("$name.json"),
            rootsMode = if (test) RootsMode.UNION else RootsMode.SINGLE_VIEW,
            rootsOverride = listOf("seal.empty.fixture"), mainClass = "seal.empty.Main")
    }

    private fun launch(classpath: List<File>): Pair<Int, String> {
        val java = File(System.getProperty("java.home")).resolve("bin/java")
        val log = File.createTempFile("launch-", ".log", work)
        val process = ProcessBuilder(java.path, "-cp", classpath.joinToString(File.pathSeparator),
            PlannedDiscoverySnapshot::class.java.name, "-").redirectErrorStream(true).redirectOutput(log).start()
        if (!process.waitFor(20, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            error("launch timed out, see $log")
        }
        return process.exitValue() to log.readText()
    }

    private fun files(root: File): Map<String, ByteArray> = root.walkTopDown().filter(File::isFile)
        .associate { it.relativeTo(root).invariantSeparatorsPath to it.readBytes() }

    private fun jar(file: File, entries: Map<String, ByteArray> = emptyMap(), links: String? = null, stored: Boolean = false): File {
        file.parentFile.mkdirs()
        val manifest = links?.let {
            Manifest().apply {
                mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
                mainAttributes[Attributes.Name.CLASS_PATH] = it
            }
        }
        file.outputStream().use { output ->
            val jar = if (manifest == null) JarOutputStream(output) else JarOutputStream(output, manifest)
            jar.use {
                entries.forEach { (name, bytes) ->
                    val entry = JarEntry(name)
                    if (stored) {
                        entry.method = ZipEntry.STORED
                        entry.size = bytes.size.toLong()
                        entry.crc = CRC32().apply { update(bytes) }.value
                    }
                    jar.putNextEntry(entry)
                    jar.write(bytes)
                    jar.closeEntry()
                }
            }
        }
        return file
    }
}
