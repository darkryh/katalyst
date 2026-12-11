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

    private fun write(path: String): File = root.resolve(path).apply {
        parentFile.mkdirs()
        writeText("fixture: value")
    }
}
