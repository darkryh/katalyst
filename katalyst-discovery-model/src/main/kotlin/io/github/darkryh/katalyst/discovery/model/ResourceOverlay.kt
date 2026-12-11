package io.github.darkryh.katalyst.discovery.model

import java.io.File
import java.nio.file.FileVisitOption
import java.nio.file.Files

/** Internal infrastructure shared by the runtime and Gradle plugin for classpath resource overlays. */
object ResourceOverlay {
    /**
     * Why [entry], an extra classpath entry the plan was not linked against, cannot be a resource overlay, or
     * null when it can. An absent entry is accepted because overlays such as a local configuration directory are
     * optional, unless it names a JAR, which is code and must exist. An existing entry must be a resource-only
     * directory. Gradle launches, thin launches and fat launches all apply this one rule.
     */
    fun rejection(entry: File): String? {
        if (!entry.exists()) return "$entry does not exist".takeIf { entry.name.endsWith(".jar", ignoreCase = true) }
        val forbidden = offendingPath(entry) ?: return null
        return if (forbidden == entry) "$entry is not a directory" else "$entry contains $forbidden"
    }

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
