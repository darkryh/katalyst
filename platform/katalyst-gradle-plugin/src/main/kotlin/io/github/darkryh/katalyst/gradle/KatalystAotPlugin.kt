package io.github.darkryh.katalyst.gradle

import io.github.darkryh.katalyst.discovery.model.PlanFormat
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.attributes.Usage
import org.gradle.api.file.Directory
import org.gradle.api.file.FileCollection
import org.gradle.api.plugins.JavaApplication
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.JavaExec
import org.gradle.api.tasks.SourceSet
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.application.CreateStartScripts
import org.gradle.api.tasks.bundling.AbstractArchiveTask
import org.gradle.api.tasks.testing.Test
import org.gradle.jvm.tasks.Jar
import org.gradle.jvm.toolchain.JavaLauncher
import org.gradle.jvm.toolchain.JavaToolchainService
import org.gradle.process.CommandLineArgumentProvider
import java.io.File
import java.util.concurrent.Callable

/**
 * Links the Katalyst boot plan at build time.
 *
 * - With the `application` plugin (application mode) the plan of the default launch is a task-built directory on
 *   `main.output`, so `jar`, `run`, `installDist`/`distZip` and every other consumer of the output see it, and the
 *   thin JAR and any fat archive are qualified as the last action of their archive task.
 * - With only a JVM plugin (library mode) there is no application wiring.
 * - In both modes every `Test` task gets its own plan, linked from that task's effective classpath.
 */
class KatalystAotPlugin : Plugin<Project> {
    override fun apply(target: Project) {
        val extension = target.extensions.create("katalyst", KatalystAotExtension::class.java)
        target.extensions.add("katalystAot", extension)
        extension.scanPackages.unsetConvention()
        extension.testScanPackages.unsetConvention()
        val state = SharedState(target.files())

        target.pluginManager.withPlugin("application") { wireApplication(target, extension, state) }
        target.afterEvaluate { wireTestPlans(target, extension, state) }
    }
}

/** Wiring shared between application mode and test plans. */
internal class SharedState(
    /** Every plan directory of the project, so a layout can be checked for more than one. */
    val knownPlans: org.gradle.api.file.ConfigurableFileCollection,
) {
    var defaultPlan: Provider<Directory>? = null
}

/** A configuration resolving the companions of the optional modules found in [classpath]. */
private fun companionsOf(target: Project, name: String, classpath: FileCollection): Pair<Configuration, Provider<List<String>>> {
    // The descriptors are read from the artifacts present when the dependency graph is calculated (published jars).
    // [classpath] has no producers on purpose: declaring companion dependencies must not wait for the build.
    val companions: Provider<List<String>> = target.provider { ContributorDescriptors.companions(classpath.files) }
    val configuration = target.configurations.maybeCreate(name).apply {
        isCanBeConsumed = false
        isCanBeResolved = true
        isVisible = false
        description = "Build-side AOT companions of the optional modules on the linked classpath."
        attributes.attribute(Usage.USAGE_ATTRIBUTE, target.objects.named(Usage::class.java, Usage.JAVA_RUNTIME))
        dependencies.addAllLater(companions.map { coordinates -> coordinates.map { target.dependencies.create(it) } })
    }
    return configuration to companions
}

private fun launcherOf(target: Project): Provider<JavaLauncher> {
    val java = target.extensions.getByType(JavaPluginExtension::class.java)
    return target.extensions.getByType(JavaToolchainService::class.java).launcherFor(java.toolchain)
}

private fun String.capitalized(): String = replaceFirstChar { it.uppercase() }

private fun wireApplication(target: Project, extension: KatalystAotExtension, state: SharedState) {
    val sourceSets = target.extensions.getByType(SourceSetContainer::class.java)
    val main = sourceSets.getByName(SourceSet.MAIN_SOURCE_SET_NAME)
    val runtime = target.configurations.named(main.runtimeClasspathConfigurationName)
    val launcher = launcherOf(target)
    val application = target.extensions.getByType(JavaApplication::class.java)
    val runtimeFiles: FileCollection = target.files(runtime)
    val (contributors, companions) = companionsOf(
        target, "katalystAotMainContributors", target.files(Callable { runtimeFiles.files }),
    )

    val link = target.tasks.register("katalystAot", KatalystAotTask::class.java) { generator ->
        generator.group = "build"
        generator.description = "Links the Katalyst boot plan of the application launch and emits JVM call sites."
        generator.applicationClasses.from(main.output.classesDirs)
        generator.runtimeArtifacts.from(runtimeFiles)
        generator.runtimeOrder.set(runtimeFiles.elements.map { it.map { location -> location.asFile.name } })
        generator.contributorClasspath.from(contributors.incoming.artifactView { it.isLenient = true }.files)
        generator.contributorCoordinates.set(companions)
        generator.useToolchain(launcher)
        generator.planDirectory.set(target.layout.buildDirectory.dir("generated/katalyst/aot/main"))
        generator.graphFile.set(target.layout.buildDirectory.file("katalyst/katalyst-graph.json"))
        generator.rootsMode.set("SINGLE_VIEW")
        generator.mainClass.set(application.mainClass)
        generator.scanPackages.set(extension.scanPackages)
        generator.scanPackages.unsetConvention()
    }
    val plan = link.flatMap { it.planDirectory }
    state.defaultPlan = plan
    state.knownPlans.from(plan)
    // The plan is part of the main output: every consumer of the output (jar, run, installDist, packagers that take
    // the output directories) sees it without archive-specific additions.
    main.output.dir(mapOf("builtBy" to link), plan)

    val planFile = target.layout.buildDirectory.dir("generated/katalyst/aot/main").get().asFile

    // Thin layout: the application JAR is qualified against the launch layout of an installed distribution.
    target.tasks.named(main.jarTaskName, Jar::class.java).configure { jar ->
        jar.manifest.attributes(mapOf("Application-Name" to target.provider { application.applicationName }))
        jar.doLast(QualifyThinArchive(runtimeFiles, planFile, target.layout.buildDirectory.dir("katalyst/qualify/main").get().asFile))
    }

    // `run` keeps whatever classpath it has; it must be exactly the layout the plan was linked against.
    target.tasks.named("run", JavaExec::class.java).configure { run ->
        run.jvmArgumentProviders.add(LaunchJvmArguments(launchJvmOptions(extension, run.javaLauncher)))
        run.doFirst(RequireLinkedJvm(link.flatMap { it.javaVersion }, "run"))
        run.doFirst(RequireLinkedLayout(main.output + runtimeFiles, "run"))
        run.doFirst(RejectAmbiguousPlans(state.knownPlans, "run"))
    }
    qualifyFatArchives(target, extension, planFile)
    target.afterEvaluate {
        val launchOptions = launchJvmOptions(extension, launcher)
        target.tasks.named("startScripts", CreateStartScripts::class.java).configure { scripts ->
            scripts.defaultJvmOpts = launchOptions.get() + scripts.defaultJvmOpts?.toList().orEmpty()
        }
        wireLaunches(target, extension, state, main, runtimeFiles, launcher, plan)
        if (extension.aotCache.enabled.get()) wireAotCache(target, extension.aotCache, launcher)
    }
}

/** JVM options every application launch gets: compact object headers and native access, each per the extension. */
private fun launchJvmOptions(
    extension: KatalystAotExtension,
    launcher: Provider<JavaLauncher>,
): Provider<List<String>> = extension.compactObjectHeaders.zip(extension.enableNativeAccess) { compact, native ->
    compact to native
}.zip(launcher) { (compact, native), java ->
    if (java.metadata.languageVersion.asInt() < 25) emptyList()
    else buildList {
        add(if (compact) "-XX:+UseCompactObjectHeaders" else "-XX:-UseCompactObjectHeaders")
        if (native) add("--enable-native-access=ALL-UNNAMED")
    }
}

private class LaunchJvmArguments(@get:Input val options: Provider<List<String>>) : CommandLineArgumentProvider {
    override fun asArguments(): Iterable<String> = options.get()
}

/** Shadow archives are recognised by type; any other single-archive task is declared with `fatArchive(...)`. */
private fun qualifyFatArchives(target: Project, extension: KatalystAotExtension, planFile: File) {
    target.tasks.withType(AbstractArchiveTask::class.java).configureEach { archive ->
        if (isShadowArchive(archive)) archive.doLast(QualifyFatArchive(planFile))
    }
    target.afterEvaluate {
        extension.fatArchives.forEach { provider ->
            provider.configure { archive -> archive.doLast(QualifyFatArchive(planFile)) }
        }
    }
}

private fun wireLaunches(
    target: Project, extension: KatalystAotExtension, state: SharedState, main: SourceSet,
    runtimeFiles: FileCollection, launcher: Provider<JavaLauncher>, defaultPlan: Provider<Directory>,
) {
    extension.launches.all { launch ->
        val label = launch.name.capitalized()
        val (contributors, companions) = companionsOf(
            target, "katalystAot${label}Contributors", target.files(Callable { runtimeFiles.files }),
        )
        val planDir = target.layout.buildDirectory.dir("generated/katalyst/aot/launch/${launch.name}")
        val link = target.tasks.register("katalystAot$label", KatalystAotTask::class.java) { generator ->
            generator.group = "build"
            generator.description = "Links the Katalyst boot plan of the '${launch.name}' launch."
            generator.applicationClasses.from(main.output.classesDirs)
            generator.runtimeArtifacts.from(runtimeFiles)
            generator.runtimeOrder.set(runtimeFiles.elements.map { it.map { location -> location.asFile.name } })
            generator.contributorClasspath.from(contributors.incoming.artifactView { it.isLenient = true }.files)
            generator.contributorCoordinates.set(companions)
            generator.useToolchain(launcher)
            generator.planDirectory.set(planDir)
            generator.graphFile.set(target.layout.buildDirectory.file("katalyst/katalyst-${launch.name}-graph.json"))
            generator.rootsMode.set("SINGLE_VIEW")
            generator.mainClass.set(launch.mainClass)
            generator.scanPackages.set(launch.scanPackages)
            generator.scanPackages.unsetConvention()
        }
        val launchPlan = link.flatMap { it.planDirectory }
        state.knownPlans.from(launchPlan)
        // The classpath of this launch: its own plan first, the shared classes and resources, never the default plan.
        val classpath = target.files(launchPlan) + main.runtimeClasspath.minus(target.files(defaultPlan))
        target.tasks.register("run${label}", JavaExec::class.java) { run ->
            run.group = "application"
            run.description = "Runs the '${launch.name}' launch."
            run.classpath = classpath
            run.mainClass.set(launch.mainClass)
            run.javaLauncher.convention(launcher)
            run.jvmArgumentProviders.add(LaunchJvmArguments(launchJvmOptions(extension, run.javaLauncher)))
            run.doFirst(RequireLinkedJvm(link.flatMap { it.javaVersion }, "run$label"))
            run.doFirst(RejectAmbiguousPlans(state.knownPlans, "run$label"))
        }
        val qualify = target.layout.buildDirectory.dir("katalyst/qualify/${launch.name}").get().asFile
        target.tasks.register("${launch.name}Jar", Jar::class.java) { jar ->
            jar.group = "build"
            jar.description = "Assembles the thin application JAR of the '${launch.name}' launch."
            jar.archiveClassifier.set(launch.name)
            jar.from(main.output.classesDirs)
            jar.from(target.files(Callable { main.output.resourcesDir }).builtBy(main.processResourcesTaskName))
            jar.from(launchPlan)
            jar.manifest.attributes(mapOf("Main-Class" to launch.mainClass))
            jar.doLast(QualifyThinArchive(runtimeFiles, planDir.get().asFile, qualify))
        }
    }
}

/** What the plan task of one `Test` task needs from the task, captured when the task is configured. */
private class TestWiring {
    lateinit var original: FileCollection
}

private fun wireTestPlans(target: Project, extension: KatalystAotExtension, state: SharedState) {
    val sourceSets = target.extensions.findByType(SourceSetContainer::class.java) ?: return
    val wirings = linkedMapOf<String, TestWiring>()
    // The plan task of every test task known once the build script is evaluated is registered here (a task cannot
    // be registered while another is being configured); the classpath is attached when the test task is configured.
    for (name in target.tasks.withType(Test::class.java).names.toList()) {
        registerTestPlan(target, extension, state, sourceSets, name, wirings.getOrPut(name, ::TestWiring))
    }
    target.tasks.withType(Test::class.java).configureEach { testTask ->
        val wiring = wirings[testTask.name]
        if (wiring == null) {
            testTask.logger.warn("Katalyst AOT: '{}' was registered after the project was evaluated and has no boot plan; " +
                "register test tasks while the build script is evaluated.", testTask.name)
            return@configureEach
        }
        attachTestPlan(target, state, sourceSets, testTask, wiring)
    }
}

private fun registerTestPlan(
    target: Project, extension: KatalystAotExtension, state: SharedState, sourceSets: SourceSetContainer,
    name: String, wiring: TestWiring,
) {
    val planDir = target.layout.buildDirectory.dir("generated/katalyst/aot/$name")
    state.knownPlans.from(planDir)

    // The project's own outputs split from the rest of the effective classpath: classes dirs are linked as the
    // application, resource dirs and plan directories are neither application nor dependencies.
    val testClasses = target.files(Callable { target.tasks.named(name, Test::class.java).get().testClassesDirs })
    val ownClasses = Callable<Set<File>> {
        sourceSets.flatMapTo(linkedSetOf()) { it.output.classesDirs.files } + testClasses.files
    }
    val ownOutputs = Callable<Set<File>> {
        sourceSets.flatMapTo(linkedSetOf()) { it.output.files } + testClasses.files
    }
    val planDirectories = Callable<Set<File>> { state.knownPlans.files }
    val classpath = target.files(Callable { wiring.original })
    val application = target.files(Callable {
        val own = ownClasses.call()
        wiring.original.files.filter { it in own }
    }).builtBy(classpath)
    val externalFiles = Callable<List<File>> {
        val own = ownOutputs.call() + planDirectories.call()
        wiring.original.files.filter { it !in own }
    }
    val dependencies = target.files(externalFiles).builtBy(classpath)

    val (contributors, companions) = companionsOf(
        target, "katalystAot${name.capitalized()}Contributors", target.files(externalFiles),
    )
    target.tasks.register("katalystAot${name.capitalized()}", KatalystAotTask::class.java) { generator ->
        // Configuring the test task captures its classpath and launcher.
        val testTask = target.tasks.named(name, Test::class.java).get()
        generator.group = "verification"
        generator.description = "Links the Katalyst boot plan of the '$name' task's classpath."
        generator.applicationClasses.from(application)
        generator.runtimeArtifacts.from(dependencies)
        generator.runtimeOrder.set(dependencies.elements.map { it.map { location -> location.asFile.name } })
        generator.contributorClasspath.from(contributors.incoming.artifactView { it.isLenient = true }.files)
        generator.contributorCoordinates.set(companions)
        generator.useToolchain(testTask.javaLauncher)
        generator.planDirectory.set(planDir)
        generator.graphFile.set(target.layout.buildDirectory.file("katalyst/katalyst-$name-graph.json"))
        generator.rootsMode.set("UNION")
        generator.scanPackages.set(extension.testScanPackages)
        generator.scanPackages.unsetConvention()
    }
}

private fun attachTestPlan(target: Project, state: SharedState, sourceSets: SourceSetContainer, testTask: Test, wiring: TestWiring) {
    wiring.original = testTask.classpath
    val plan = target.tasks.named("katalystAot${testTask.name.capitalized()}", KatalystAotTask::class.java)
    val original = wiring.original
    val own = Callable<Set<File>> {
        sourceSets.flatMapTo(linkedSetOf<File>()) { it.output.files } + testTask.testClassesDirs.files
    }
    // The project's own outputs lead the classpath in their original order, then everything else in its original
    // order. Only this task's plan is on it: no production plan and no plan of another task that was copied in.
    val ownEntries = target.files(Callable { val outputs = own.call(); original.files.filter { it in outputs } }).builtBy(original)
    val others = target.files(Callable {
        val outputs = own.call() + state.knownPlans.files
        original.files.filter { it !in outputs }
    }).builtBy(original)
    val classpath = target.files(plan.flatMap { it.planDirectory }) + ownEntries + others
    testTask.classpath = classpath
    testTask.doFirst(RequireTestLayout(classpath))
}
