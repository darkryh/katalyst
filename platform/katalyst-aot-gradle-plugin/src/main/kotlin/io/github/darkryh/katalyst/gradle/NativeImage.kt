package io.github.darkryh.katalyst.gradle

import io.github.darkryh.katalyst.aot.NativeMetadata
import org.graalvm.buildtools.gradle.dsl.GraalVMExtension
import org.graalvm.buildtools.gradle.tasks.BuildNativeImageTask
import org.gradle.api.DefaultTask
import org.gradle.api.Project
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.LocalState
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

/** Isolate the optional plugin's types from JVM-only consumers. */
internal fun wireNativeImage(target: Project, javaVersion: Provider<Int>) {
    val binary = target.extensions.getByType(GraalVMExtension::class.java).binaries.getByName("main")
    val output = target.layout.buildDirectory.dir("generated/katalyst/native")
    // A plain directory provider avoids a dependency cycle. Only nativeCompile consumes the receipt.
    // The official plugin resolves a self dependency. In particular with file dependencies this
    // can put the application jar last. Keep all image inputs but honor the linked launch order.
    val original = binary.classpath.from.toList()
    // The image configuration copies the declared dependencies, but not the exclusions, of the runtime classpath.
    target.configurations.named("nativeImageClasspath") {
        it.extendsFrom(target.configurations.getByName("runtimeClasspath"))
    }
    binary.classpath.setFrom(target.tasks.named("jar"), target.configurations.named("runtimeClasspath"), original, output)
    val inputs = binary.classpath.minus(target.files(output))
    val generate = target.tasks.register("katalystNative", NativeMetadataTask::class.java) {
        it.group = "build"
        it.description = "Verifies the native launch and writes Katalyst reachability metadata."
        it.imageClasspath.from(inputs)
        it.mainClass.set(binary.mainClass)
        it.javaVersion.set(javaVersion)
        it.coordinates.set(target.provider { "${target.group.toString().ifBlank { "unspecified" }}/${target.name}" })
        it.destination.set(output)
        it.scanCache.set(target.layout.buildDirectory.dir("katalyst/native-scan"))
    }
    target.tasks.named("generateResourcesConfigFile").configure { it.dependsOn(generate) }
    target.tasks.named("nativeCompile", BuildNativeImageTask::class.java).configure { task ->
        task.dependsOn(generate)
        task.doFirst {
            val compile = it as BuildNativeImageTask
            val options = compile.options.get()
            val dir = output.get().asFile
            check(!compile.classpathJar.isPresent && !options.useFatJar.get() && dir in options.classpath.files) {
                "nativeCompile requires the verified Katalyst image classpath and metadata directory"
            }
            // Raw launcher arguments are appended after the plugin's classpath.
            check(options.buildArgs.get().none { arg ->
                arg.substringBefore('=').substringBefore(' ') in setOf("-cp", "-classpath", "--class-path", "-jar", "-H:Class")
            }) { "Configure the native classpath and main through graalvmNative instead of buildArgs" }
            val entries = options.classpath.files.filterNot { file -> file == dir }
            NativeMetadata.checkInputs(entries, options.mainClass.get(), dir)
        }
    }
}

/** The raw archive bytes (including ZIP comments) and their order both affect seal verification. */
@CacheableTask
internal abstract class NativeMetadataTask : DefaultTask() {
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE) abstract val imageClasspath: ConfigurableFileCollection
    @get:Input val order get() = imageClasspath.files.map { it.name }
    @get:Input abstract val mainClass: Property<String>
    @get:Input abstract val javaVersion: Property<Int>
    @get:Input abstract val coordinates: Property<String>
    @get:OutputDirectory abstract val destination: DirectoryProperty
    @get:LocalState abstract val scanCache: DirectoryProperty

    @TaskAction
    fun generate() {
        NativeMetadata.generate(imageClasspath.files.toList(), mainClass.get(), javaVersion.get(),
            coordinates.get(), destination.get().asFile, scanCache.get().asFile)
    }
}
