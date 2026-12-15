package io.github.darkryh.katalyst.gradle

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.attributes.Usage
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.Directory
import org.gradle.api.file.FileCollection
import org.gradle.api.plugins.JavaApplication
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.plugins.jvm.JvmTestSuite
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.JavaExec
import org.gradle.api.tasks.SourceSet
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.tasks.application.CreateStartScripts
import org.gradle.api.tasks.bundling.AbstractArchiveTask
import org.gradle.api.tasks.testing.Test
import org.gradle.jvm.tasks.Jar
import org.gradle.jvm.toolchain.JavaLauncher
import org.gradle.jvm.toolchain.JavaToolchainService
import org.gradle.process.CommandLineArgumentProvider
import org.gradle.testing.base.TestingExtension
import java.io.File
import java.util.concurrent.Callable

/**
 * Links the Katalyst boot plan at build time.
 *
 * - With the `application` plugin (application mode) the plan of the default launch is a task-built directory on
 *   `main.output`, so `jar`, `run`, `installDist`/`distZip` and every other consumer of the output see it, and the
 *   thin JAR and any fat archive are qualified as the last action of their archive task.
 * - With only a JVM plugin (library mode) there is no application wiring.
 * - In both modes each `Test` task and opted-in JavaExec gets a plan linked from its effective classpath.
 */
class KatalystAotPlugin : Plugin<Project> {
    override fun apply(target: Project) {
        val extension = target.extensions.create("katalyst", KatalystAotExtension::class.java)
        target.extensions.add("katalystAot", extension)
        extension.dependencyManagement.enabled.convention(false)
        extension.enableNative = {
            check(target.pluginManager.hasPlugin("application")) { "Managed native builds require an application module" }
            if (!target.pluginManager.hasPlugin("org.graalvm.buildtools.native")) {
                try {
                    target.pluginManager.apply("org.graalvm.buildtools.native")
                } catch (missing: org.gradle.api.plugins.UnknownPluginException) {
                    throw org.gradle.api.GradleException("Standalone AOT builds must supply org.graalvm.buildtools.native", missing)
                }
            }
        }
        extension.scanPackages.unsetConvention()
        extension.testScanPackages.unsetConvention()
        val state = SharedState(target.files())

        registerLinkageAttribute(target)
        target.pluginManager.withPlugin("application") { wireApplication(target, extension, state) }
        target.pluginManager.withPlugin("jvm-test-suite") {
            target.extensions.getByType(TestingExtension::class.java).suites.withType(JvmTestSuite::class.java).configureEach {
                requestUnlinkedRuntime(target, state, it.sources)
            }
        }
        target.afterEvaluate {
            if (extension.native.enabled.get()) extension.enableNative()
            if (extension.native.requested) {
                check(target.pluginManager.hasPlugin("application") && target.pluginManager.hasPlugin("org.graalvm.buildtools.native")) {
                    "Katalyst native.pgo requires the application and org.graalvm.buildtools.native plugins"
                }
            }
            wireClasspathPlans(target, extension, state)
        }
    }
}

/** Wiring shared between application mode and test plans. */
internal class SharedState(
    /** Every plan directory of the project, so a layout can be checked for more than one. */
    val knownPlans: org.gradle.api.file.ConfigurableFileCollection,
) {
    var defaultPlan: Provider<Directory>? = null
    val unlinkedRuntimeConfigurations = mutableSetOf<String>()
}

/** A configuration resolving the companions of the optional modules found in [classpath]. */
private fun companionsOf(target: Project, name: String, classpath: FileCollection): Pair<Configuration, Provider<List<String>>> {
    // The descriptors are read from the artifacts present when the dependency graph is calculated (published jars).
    // [classpath] has no producers on purpose: declaring companion dependencies must not wait for the build.
    val companions = target.providers.of(ContributorDescriptors::class.java) {
        it.parameters.classpath.from(classpath)
    }
    val configuration = target.configurations.maybeCreate(name).apply {
        isCanBeConsumed = false
        isCanBeResolved = true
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
    exposeUnlinkedRuntime(target, main)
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
        generator.runtimeOrder.set(runtimeFiles.linkedOrder())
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

    // The linked entries must remain in order; optional resource directories can be added anywhere.
    target.tasks.named("run", JavaExec::class.java).configure { run ->
        run.jvmArgumentProviders.add(LaunchJvmArguments(launchJvmOptions(extension, run.javaLauncher)))
        run.doFirst(RequireLinkedJvm(link.flatMap { it.javaVersion }, "run"))
        run.doFirst(RequireLinkedLayout(main.output + runtimeFiles, "run"))
        run.doFirst(RejectAmbiguousPlans(state.knownPlans, "run"))
    }
    qualifyFatArchives(target, extension, planFile)
    target.pluginManager.withPlugin("org.graalvm.buildtools.native") {
        wireNativeImage(target, link, extension.native)
    }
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
            generator.runtimeOrder.set(runtimeFiles.linkedOrder())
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

/** Captures the classpath once and uses the same partition for linking and launching. */
private class ClasspathPlan(target: Project, sourceSets: List<SourceSet>, knownPlans: FileCollection) {
    lateinit var original: FileCollection
    val testClasses = target.files()
    val projectArtifacts = target.files()
    private val allClasses = target.files(sourceSets.map { it.output.classesDirs }, testClasses)
    private val allOutputs = target.files(sourceSets.map { it.output }, testClasses)
    private val classpath = target.files(Callable { original })

    val application = target.files(Callable {
        val classes = allClasses.files
        original.files.filter { it in classes }
    }).builtBy(classpath)
    val ownEntries = target.files(Callable {
        val outputs = allOutputs.files - knownPlans.files
        original.files.filter { it in outputs }
    }).builtBy(classpath)
    val externalFiles = Callable {
        val excluded = allOutputs.files + knownPlans.files
        original.files.filter { it !in excluded }
    }
    val dependencies = target.files(externalFiles).builtBy(classpath)
    val projectDependencies = target.files(Callable {
        val projects = projectArtifacts.files
        externalFiles.call().filter { it in projects }
    }).builtBy(classpath)
}

private fun FileCollection.linkedOrder(): Provider<List<String>> =
    elements.map { files -> files.map { it.asFile.name } }

private fun requestUnlinkedRuntime(target: Project, state: SharedState, sourceSet: SourceSet) {
    val name = sourceSet.runtimeClasspathConfigurationName
    if (sourceSet.name != SourceSet.MAIN_SOURCE_SET_NAME && state.unlinkedRuntimeConfigurations.add(name)) {
        target.configurations.named(name).configure {
            it.attributes.attribute(LINKAGE, UNLINKED)
        }
    }
}

private fun wireClasspathPlans(target: Project, extension: KatalystAotExtension, state: SharedState) {
    // A suite registered with the JVM test suite DSL can still be unrealized at this point.
    val suiteSources = target.extensions.findByType(TestingExtension::class.java)
        ?.suites?.withType(JvmTestSuite::class.java)
        ?.flatMap { suite -> suite.targets.map { it.testTask.name to suite.sources } }
        ?.toMap().orEmpty()
    val sourceSets = target.extensions.findByType(SourceSetContainer::class.java)?.toList().orEmpty()
    val execs = extension.closeLinkRegistration()
    val plans = linkedMapOf<String, Pair<TaskProvider<KatalystAotTask>, ClasspathPlan>>()
    // Gradle doesn't allow task registration while configuring a task. Register the plan tasks now and capture
    // each launch's effective classpath when its own configuration actions have run.
    for (name in target.tasks.withType(Test::class.java).names.toList()) {
        val task = target.tasks.named(name, Test::class.java)
        val wiring = ClasspathPlan(target, sourceSets, state.knownPlans)
        plans[name] = registerClasspathPlan(target, extension, state, task, wiring, name, name) to wiring
    }
    target.tasks.withType(Test::class.java).configureEach { test ->
        val registration = plans[test.name]
        if (registration == null) {
            test.logger.warn("Katalyst AOT: '{}' was registered after the project was evaluated and has no boot plan; " +
                "register test tasks while the build script is evaluated.", test.name)
        } else {
            val (plan, wiring) = registration
            attachClasspathPlan(target, state, sourceSets, test, plan, wiring, suiteSources[test.name])
        }
    }
    for (task in execs) {
        val wiring = ClasspathPlan(target, sourceSets, state.knownPlans)
        val plan = registerClasspathPlan(
            target, extension, state, task, wiring, "exec/${task.name}", "exec${task.name.capitalized()}",
        )
        task.configure { attachClasspathPlan(target, state, sourceSets, it, plan, wiring) }
    }
}

private fun registerClasspathPlan(
    target: Project, extension: KatalystAotExtension, state: SharedState, task: TaskProvider<out Task>,
    wiring: ClasspathPlan, outputName: String, linkName: String,
): TaskProvider<KatalystAotTask> {
    val name = task.name
    val planDir = target.layout.buildDirectory.dir("generated/katalyst/aot/$outputName")
    state.knownPlans.from(planDir)
    val (contributors, companions) = companionsOf(
        target, "katalystAot${linkName.capitalized()}Contributors", target.files(wiring.externalFiles),
    )
    val projectPath = target.path
    return target.tasks.register("katalystAot${linkName.capitalized()}", KatalystAotTask::class.java) { generator ->
        // Configuring the launching task captures its classpath and launcher.
        val launch = task.get()
        generator.group = "verification"
        generator.description = "Links the Katalyst boot plan of the '$name' task's classpath."
        generator.applicationClasses.from(wiring.application)
        generator.runtimeArtifacts.from(wiring.dependencies)
        generator.runtimeOrder.set(wiring.dependencies.linkedOrder())
        generator.projectRuntimeArtifacts.from(wiring.projectDependencies)
        generator.testProjectPath.set(projectPath)
        generator.contributorClasspath.from(contributors.incoming.artifactView { it.isLenient = true }.files)
        generator.contributorCoordinates.set(companions)
        generator.useToolchain(if (launch is Test) launch.javaLauncher else (launch as JavaExec).javaLauncher)
        generator.planDirectory.set(planDir)
        generator.graphFile.set(target.layout.buildDirectory.file("katalyst/katalyst-${outputName.replace('/', '-')}-graph.json"))
        generator.rootsMode.set("UNION")
        generator.scanPackages.set(extension.testScanPackages)
        generator.scanPackages.unsetConvention()
    }
}

private fun attachClasspathPlan(
    target: Project, state: SharedState, sourceSets: List<SourceSet>, task: Task,
    plan: TaskProvider<KatalystAotTask>, wiring: ClasspathPlan, suiteSource: SourceSet? = null,
) {
    val original = task.linkableClasspath
    wiring.original = original
    if (task is Test) wiring.testClasses.from(task.testClassesDirs)
    // JavaExec wraps the assigned classpath in a ConfigurableFileCollection. Inspect its sources without resolving it.
    val classpathSources = generateSequence(original) {
        (it as? ConfigurableFileCollection)?.from?.singleOrNull() as? FileCollection
    }.toList()
    val sourceSet = sourceSets.firstOrNull {
        val runtimeClasspath = it.runtimeClasspath
        val runtime = target.configurations.getByName(it.runtimeClasspathConfigurationName)
        classpathSources.any { source -> source === runtimeClasspath || source === runtime }
    }
    val unlinkedSourceSet = sourceSet ?: if (task is Test) {
        suiteSource ?: sourceSets.firstOrNull { it.output.classesDirs === task.testClassesDirs }
            ?: sourceSets.firstOrNull { it.name == SourceSet.TEST_SOURCE_SET_NAME }
    } else null
    unlinkedSourceSet?.let { requestUnlinkedRuntime(target, state, it) }

    // A composed classpath may hide its source sets. ClasspathPlan intersects these candidates with the launch files.
    for (sources in sourceSet?.let(::listOf) ?: sourceSets) {
        val runtime = target.configurations.getByName(sources.runtimeClasspathConfigurationName)
        if (!runtime.isCanBeResolved) continue
        wiring.projectArtifacts.from(runtime.incoming.artifactView { view ->
            // This view only classifies files. The actual launch classpath still reports resolution errors.
            view.isLenient = true
            view.componentFilter { it is ProjectComponentIdentifier }
        }.files)
    }

    // Keep the launch and linker in the same order. The only plan on the launch classpath is this task's plan.
    val classpath = target.files(plan.flatMap { it.planDirectory }) + wiring.ownEntries + wiring.dependencies
    if (task is Test) {
        task.classpath = classpath
        task.doFirst(RequireClasspathPlanLayout(classpath))
    } else {
        (task as JavaExec).classpath = classpath
        task.doFirst(RequireLinkedLayout(classpath, task.path))
        task.doFirst(RejectAmbiguousPlans(state.knownPlans, task.path))
    }
}

internal val Task.linkableClasspath: FileCollection
    get() = if (this is Test) classpath else (this as JavaExec).classpath
