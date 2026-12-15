package io.github.darkryh.katalyst.gradle

import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.io.File

private fun JsonReader.readRecord(table: String): Boolean {
    val symbol = table == "types" || table == "methods"
    var id = false
    var context = false
    var named = false
    var sampled = false
    beginObject()
    while (hasNext()) {
        when (nextName()) {
            "id" -> id = peek() == JsonToken.NUMBER && nextLong() >= 0
            "name" -> named = peek() == JsonToken.STRING && nextString().isNotBlank()
            "ctx" -> context = peek() == JsonToken.STRING && nextString().isNotBlank()
            "records" -> {
                beginArray()
                while (hasNext()) {
                    require(peek() == JsonToken.NUMBER) { "Expected numeric data in $table" }
                    if (nextLong() > 0) sampled = true
                }
                endArray()
            }
            else -> skipValue()
        }
    }
    endObject()
    require(if (symbol) id && named else context) { "Invalid record in $table" }
    return !symbol && sampled
}

// Profiles can be hundreds of MB. Check their shape without constructing a JSON tree.
// GraalVM itself handles compatibility of the individual records with the application.
internal fun validateProfile(file: File) {
    try {
        require(file.isFile && file.extension == "iprof") { "Expected a regular .iprof file" }
        JsonReader(file.bufferedReader()).use { reader ->
            val seen = mutableSetOf<String>()
            var samples = false
            reader.beginObject()
            while (reader.hasNext()) {
                val key = reader.nextName()
                require(seen.add(key)) { "Duplicate profile key $key" }
                when {
                    key == "version" -> require(reader.peek() == JsonToken.STRING && reader.nextString().isNotBlank())
                    key == "types" || key == "methods" || key.endsWith("Profiles") -> {
                        reader.beginArray()
                        if (!key.endsWith("Profiles")) require(reader.hasNext()) { "Empty $key" }
                        while (reader.hasNext()) {
                            if (reader.readRecord(key)) samples = true
                        }
                        reader.endArray()
                    }
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
            require(reader.peek() == JsonToken.END_DOCUMENT && samples && seen.containsAll(listOf("version", "types", "methods"))) {
                "Expected types, methods, version and recorded profile data"
            }
        }
    } catch (error: Exception) {
        throw GradleException("Invalid GraalVM profile $file: ${error.message}", error)
    }
}

/** Stage only the requested profiles, never previous runs or a partially written profile. */
@DisableCachingByDefault(because = "Application profiles remain local to the build")
internal abstract class NativeProfilesTask : DefaultTask() {
    @get:InputFiles @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val profiles: ConfigurableFileCollection

    @get:OutputDirectory abstract val destination: DirectoryProperty

    @TaskAction
    fun prepare() {
        val inputs = profiles.files
        require(inputs.isNotEmpty()) { "Configure pgo.training or supply pgo.profiles before building an optimized image" }
        val dir = destination.get().asFile
        require(inputs.none { it.canonicalFile.startsWith(dir.canonicalFile) }) {
            "Keep source profiles outside the generated staging directory"
        }
        inputs.forEach(::validateProfile)
        dir.listFiles().orEmpty().forEach { existing ->
            check(existing.isFile && existing.name.matches(Regex("profile-[0-9]+[.]iprof")) && existing.delete()) {
                "Unexpected file in generated PGO directory: $existing"
            }
        }
        inputs.forEachIndexed { index, file -> file.copyTo(dir.resolve("profile-$index.iprof")) }
    }
}
