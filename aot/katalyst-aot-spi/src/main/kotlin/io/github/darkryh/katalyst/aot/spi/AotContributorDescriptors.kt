package io.github.darkryh.katalyst.aot.spi

import java.io.File
import java.io.InputStream
import java.util.Properties
import java.util.zip.ZipFile

/** The required build-side companions advertised by the effective runtime classpath. */
object AotContributorDescriptors {
    /** Where an optional runtime module declares its section and companion. */
    const val RESOURCE = "META-INF/katalyst/aot-contributor.properties"

    /** A required contributor, with the artifact that declared it for diagnostics. */
    data class Descriptor(val id: String, val companion: String, val origin: File)

    /** Reads runtime JAR and exploded resource entries and verifies the version and section IDs. */
    fun read(runtime: Iterable<File>): List<Descriptor> {
        val descriptors = linkedMapOf<String, Descriptor>()
        for (file in runtime.distinct()) {
            val properties = when {
                file.isDirectory -> file.resolve(RESOURCE).takeIf(File::isFile)?.inputStream()?.use(::properties)
                file.isFile && file.extension.equals("jar", ignoreCase = true) -> ZipFile(file).use { zip ->
                    zip.getEntry(RESOURCE)?.let { zip.getInputStream(it).use(::properties) }
                }
                else -> null
            } ?: continue
            val id = properties.getProperty("section")?.trim()
            val spi = properties.getProperty("spi")?.trim()
            val companion = properties.getProperty("companion")?.trim()
            require(!id.isNullOrEmpty()) { "AOT contributor descriptor in $file has no section ID" }
            require(spi == AotContributor.VERSION.toString()) {
                "AOT contributor '$id' in $file declares SPI $spi, expected ${AotContributor.VERSION}"
            }
            require(!companion.isNullOrEmpty()) { "AOT contributor '$id' in $file has no required companion coordinate" }
            val previous = descriptors.putIfAbsent(id, Descriptor(id, companion, file))
            require(previous == null) { "Duplicate AOT contributor section '$id' in ${previous?.origin} and $file" }
        }
        return descriptors.values.sortedBy { it.id }
    }

    private fun properties(input: InputStream): Properties = Properties().apply { load(input) }
}
