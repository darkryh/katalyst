package io.github.darkryh.katalyst.discovery.model

import java.io.File
import java.nio.file.FileVisitOption
import java.nio.file.Files

/** Internal infrastructure shared by the runtime and Gradle plugin for classpath resource overlays. */
object ResourceOverlay {
    /**
     * Returns the entry itself if it is not a directory, or the first class file or Katalyst metadata path
     * found in it. Returns null for a resource-only directory. Directory symlinks are followed.
     */
    fun offendingPath(entry: File): File? {
        if (!entry.isDirectory) return entry
        val root = entry.toPath()
        return Files.walk(root, FileVisitOption.FOLLOW_LINKS).use { paths ->
            paths.filter { path ->
                val relative = root.relativize(path).toString().replace(File.separatorChar, '/')
                relative.equals("META-INF/katalyst", ignoreCase = true) ||
                    (relative.endsWith(".class", ignoreCase = true) && !Files.isDirectory(path))
            }.findFirst().orElse(null)?.toFile()
        }
    }
}
