package io.github.darkryh.katalyst.gradle

import io.github.darkryh.katalyst.aot.NativeMetadata
import io.github.darkryh.katalyst.aot.NativeRule
import org.graalvm.buildtools.gradle.dsl.GraalVMExtension
import org.graalvm.buildtools.gradle.dsl.NativeImageOptions
import org.graalvm.buildtools.gradle.tasks.BuildNativeImageTask
import org.gradle.api.DefaultTask
import org.gradle.api.Project
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.LocalState
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.TaskProvider

/** Isolate the optional plugin's types from JVM-only consumers. */
internal fun wireNativeImage(target: Project, link: TaskProvider<KatalystAotTask>, settings: KatalystNative) {
    val rules = settings.reflection.rules.map { NativeRule.canonical(it) }
    val binary = target.extensions.getByType(GraalVMExtension::class.java).binaries.getByName("main")
    binary.buildArgs.addAll(settings.buildArgs)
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
        it.javaVersion.set(link.flatMap { task -> task.javaVersion })
        it.rules.set(rules)
        it.platformHome.set(link.flatMap { task -> task.platformHome })
        it.platformImage.set(it.platformHome.file("lib/modules").filter { rules.get().isNotEmpty() })
        it.report.set(target.layout.buildDirectory.file("reports/katalyst/native-reflection.txt"))
        it.coordinates.set(target.provider { "${target.group.toString().ifBlank { "unspecified" }}/${target.name}" })
        it.destination.set(output)
        it.scanCache.set(target.layout.buildDirectory.dir("katalyst/native-scan"))
    }
    target.tasks.named("generateResourcesConfigFile").configure { it.dependsOn(generate) }
    fun verified(name: String) = target.tasks.named(name, BuildNativeImageTask::class.java).also { provider ->
        provider.configure { task ->
            task.dependsOn(generate)
            task.inputs.property("katalystReflectionRules", rules)
            task.doFirst {
                val compile = it as BuildNativeImageTask
                val options = compile.options.get()
                val dir = output.get().asFile
                check(!compile.classpathJar.isPresent && !options.useFatJar.get() && dir in options.classpath.files) {
                    "${compile.name} requires the verified Katalyst image classpath and metadata directory"
                }
                // Raw launcher arguments are appended after the plugin's classpath.
                check(options.buildArgs.get().none { arg ->
                    arg.substringBefore('=').substringBefore(' ') in setOf("-cp", "-classpath", "--class-path", "-jar", "-H:Class")
                }) { "Configure the native classpath and main through graalvmNative instead of buildArgs" }
                val entries = options.classpath.files.filterNot { file -> file == dir }
                NativeMetadata.checkInputs(entries, options.mainClass.get(), dir, rules.get())
            }
        }
    }
    verified("nativeCompile")
    target.afterEvaluate {
        if (settings.requested) wirePgo(target, settings.tuning, binary, ::verified)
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
    @get:Input abstract val rules: ListProperty<NativeRule>
    @get:Internal abstract val platformHome: DirectoryProperty
    @get:InputFile @get:Optional @get:PathSensitive(PathSensitivity.NONE) abstract val platformImage: RegularFileProperty
    @get:OutputFile abstract val report: RegularFileProperty
    @get:LocalState abstract val scanCache: DirectoryProperty

    @TaskAction
    fun generate() {
        NativeMetadata.generate(imageClasspath.files.toList(), mainClass.get(), javaVersion.get(),
            coordinates.get(), destination.get().asFile, scanCache.get().asFile, rules.get(), report.get().asFile, platformHome.get().asFile)
    }
}

private fun wirePgo(
    project: Project,
    settings: NativePgo,
    main: NativeImageOptions,
    verified: (String) -> TaskProvider<BuildNativeImageTask>,
) {
    val binaries = project.extensions.getByType(GraalVMExtension::class.java).binaries
    val base = project.layout.buildDirectory.dir("native/katalyst")
    val profiles = project.tasks.register("nativeProfiles", NativeProfilesTask::class.java) {
        it.group = "build"
        it.description = "Validates and stages the selected GraalVM profiles."
        it.profiles.from(settings.profiles)
        it.destination.set(base.map { dir -> dir.dir("profiles") })
    }

    fun variant(name: String, instrument: Boolean): TaskProvider<BuildNativeImageTask> {
        val options = binaries.create(name)
        options.mainClass.set(main.mainClass)
        options.imageName.set(main.imageName)
        options.javaLauncher.convention(main.javaLauncher.map { it })
        options.classpath.setFrom(main.classpath)
        options.configurationFileDirectories.setFrom(main.configurationFileDirectories)
        options.excludeConfig.set(main.excludeConfig)
        options.systemProperties.set(main.systemProperties)
        options.environmentVariables.set(main.environmentVariables)
        options.jvmArgs.set(main.jvmArgs)
        options.runtimeArgs.set(main.runtimeArgs)
        options.debug.set(main.debug)
        options.verbose.set(main.verbose)
        options.quickBuild.set(false)
        options.pgoInstrument.set(instrument)
        options.buildArgs.set(main.buildArgs.zip(settings.buildArgs) { common, extra -> common + extra })
        options.buildArgs.addAll(settings.garbageCollector.map { collector ->
            when (collector) {
                NativeGarbageCollector.DEFAULT -> emptyList()
                NativeGarbageCollector.SERIAL -> listOf("--gc=serial")
                NativeGarbageCollector.G1 -> listOf("--gc=G1")
            }
        })
        if (!instrument) {
            options.buildArgs.add("-O3")
            options.pgoProfilesDirectory.set(profiles.flatMap { it.destination })
        }
        return verified("native${name.replaceFirstChar(Char::uppercase)}Compile").also { task ->
            task.configure { compile ->
                compile.doFirst {
                    val actual = (it as BuildNativeImageTask).options.get()
                    val args = actual.buildArgs.get()
                    check(!actual.quickBuild.get() && actual.pgoInstrument.get() == instrument &&
                        actual.pgoProfilesDirectory.isPresent != instrument &&
                        args.none { arg -> arg.startsWith("--pgo") || arg.startsWith("-O") && (instrument || arg != "-O3") } &&
                        args.count { arg -> arg.startsWith("--gc=") } <= 1
                    ) { "Conflicting PGO, quick-build or collector settings for ${it.name}" }
                }
            }
        }
    }

    fun workload(
        name: String,
        image: TaskProvider<BuildNativeImageTask>,
        launch: NativeWorkload,
        training: Boolean,
    ): TaskProvider<NativeWorkloadTask> {
        launch.workingDirectory.convention(project.layout.projectDirectory)
        return project.tasks.register(name, NativeWorkloadTask::class.java) {
            it.group = if (training) "build" else "verification"
            it.description = if (training) "Collects a native profile." else "Checks the optimized native executable."
            it.dependsOn(image)
            it.executable.set(image.flatMap { build -> build.outputFile })
            it.runtimeArgs.set(main.runtimeArgs)
            it.workload.set(launch)
            it.measure.set(launch.measures)
            it.report.set(project.layout.buildDirectory.file("reports/katalyst/$name.json"))
            if (training) it.profile.set(base.map { dir -> dir.file("training/application.iprof") })
        }
    }

    val instrumented = variant("instrumented", true)
    if (settings.trains) {
        val train = workload("nativeTrain", instrumented, settings.train, true)
        profiles.configure { task -> task.profiles.from(train.flatMap { it.profile }) }
    }
    val optimized = variant("optimized", false)
    if (settings.verifies) workload("nativeVerify", optimized, settings.verify, false)
}
