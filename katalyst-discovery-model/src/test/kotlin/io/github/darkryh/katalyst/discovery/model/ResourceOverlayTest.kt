package io.github.darkryh.katalyst.discovery.model

import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ResourceOverlayTest {
    @TempDir
    lateinit var root: File

    @Test
    fun `accepts an empty directory`() {
        assertNull(ResourceOverlay.offendingPath(root))
    }

    @Test
    fun `accepts nested resources and directories named like classes`() {
        write("nested/Example.class/application-local.yaml")
        write("META-INF/services/service.txt")
        assertNull(ResourceOverlay.offendingPath(root))
    }

    @Test
    fun `rejects a class file at depth`() {
        val file = write("nested/pkg/Example.class")
        assertEquals(file, ResourceOverlay.offendingPath(root))
    }

    @Test
    fun `rejects even an empty Katalyst metadata directory`() {
        val metadata = root.resolve("META-INF/katalyst").apply { mkdirs() }
        assertEquals(metadata, ResourceOverlay.offendingPath(root))
    }

    @Test
    fun `rejects Katalyst metadata regardless of case`() {
        val file = write("meta-inf/KATALYST/extra.txt")
        assertEquals(file.parentFile, ResourceOverlay.offendingPath(root))
    }

    @Test
    fun `rejects a regular file`() {
        val file = write("application-local.yaml")
        assertEquals(file, ResourceOverlay.offendingPath(file))
    }

    @Test
    fun `follows symlinked directories`() {
        val overlay = root.resolve("overlay").apply { mkdir() }
        val target = root.resolve("target").apply { mkdir() }
        val link = overlay.resolve("alias")
        Files.createSymbolicLink(link.toPath(), target.toPath())
        assertNull(ResourceOverlay.offendingPath(overlay))

        target.resolve("Hidden.class").writeText("class bytes")
        assertEquals(link.resolve("Hidden.class"), ResourceOverlay.offendingPath(overlay))
    }

    // Pins finding 14: each launch path applied its own rule to an absent overlay and to metadata-only directories.
    @Test
    fun `an absent overlay is optional unless it names a JAR`() {
        assertNull(ResourceOverlay.rejection(root.resolve("config-local")))
        assertEquals("${root.resolve("extra.JAR")} does not exist", ResourceOverlay.rejection(root.resolve("extra.JAR")))
    }

    @Test
    fun `rejection explains each forbidden overlay`() {
        val metadata = write("with-metadata/META-INF/katalyst/extra.txt").parentFile
        val moduleInfo = write("with-module/module-info.class")
        val file = write("plain.yaml")
        assertEquals("${root.resolve("with-metadata")} contains $metadata", ResourceOverlay.rejection(root.resolve("with-metadata")))
        assertEquals("${root.resolve("with-module")} contains $moduleInfo", ResourceOverlay.rejection(root.resolve("with-module")))
        assertEquals("$file is not a directory", ResourceOverlay.rejection(file))
    }

    private fun write(path: String): File = root.resolve(path).apply {
        parentFile.mkdirs()
        writeText("fixture: value")
    }
}
