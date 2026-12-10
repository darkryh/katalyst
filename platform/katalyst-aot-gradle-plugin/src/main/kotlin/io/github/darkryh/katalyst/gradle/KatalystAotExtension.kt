package io.github.darkryh.katalyst.gradle

import org.gradle.api.Action
import org.gradle.api.Named
import org.gradle.api.NamedDomainObjectContainer
import org.gradle.api.model.ObjectFactory
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.tasks.bundling.AbstractArchiveTask
import javax.inject.Inject

/** Settings for Katalyst application linking (`katalyst { ... }`). */
abstract class KatalystAotExtension @Inject constructor(objects: ObjectFactory) {
    /**
     * Exact production scan roots of the application launch. Set this when the linker cannot infer the final
     * application DSL call. The final DSL roots must match this declaration.
     */
    abstract val scanPackages: ListProperty<String>

    /**
     * Package roots covered by the plan of every `Test` task. Unset (the default) means the packages of the
     * classes in the project's own outputs: the main source set and the suite's own classes. Set it to replace that
     * default, for example to include fixtures that live in a dependency or to leave a deliberately unlinkable
     * fixture package out of the linked coverage. A test can only select scan roots inside this coverage.
     */
    abstract val testScanPackages: ListProperty<String>

    /**
     * Further launches of the same module (a second `main`). Each gets its own plan output, graph export, `run<Name>`
     * and `<name>Jar` tasks. The default launch is `application.mainClass`.
     */
    val launches: NamedDomainObjectContainer<KatalystLaunch> = objects.domainObjectContainer(KatalystLaunch::class.java)

    /** Configures [launches]. */
    fun launches(action: Action<NamedDomainObjectContainer<KatalystLaunch>>) = action.execute(launches)

    /** Enables compact object headers for application launches on JDK 25 and newer. Defaults to true. */
    abstract val compactObjectHeaders: Property<Boolean>

    /**
     * Grants native access to the class path (`--enable-native-access=ALL-UNNAMED`) for application launches.
     * Defaults to true: the terminal libraries under the TUI inspector load native code, and JDK 24+ prints a
     * restricted-method warning for every caller that has not been granted it.
     */
    abstract val enableNativeAccess: Property<Boolean>

    init {
        compactObjectHeaders.convention(true)
        enableNativeAccess.convention(true)
    }

    /** Optional HotSpot AOT cache for the installed application. */
    val aotCache: KatalystAotCache = objects.newInstance(KatalystAotCache::class.java)

    /** Configures [aotCache]. */
    fun aotCache(action: Action<KatalystAotCache>) = action.execute(aotCache)

    internal val fatArchives = mutableListOf<TaskProvider<out AbstractArchiveTask>>()

    /**
     * Declares an archive task that bundles the whole application classpath into one file, such as a custom fat-jar
     * task. The final archive is qualified after the task runs and the task fails when it cannot be qualified.
     * Tasks from the Shadow plugin are recognised without this call.
     */
    fun fatArchive(task: TaskProvider<out AbstractArchiveTask>) {
        fatArchives += task
    }
}

/** One launch (main class) of the module, linked and packaged separately from the default launch. */
abstract class KatalystLaunch @Inject constructor(private val launchName: String) : Named {
    override fun getName(): String = launchName

    /** The JVM entry point of this launch. */
    abstract val mainClass: Property<String>

    /** Exact production scan roots of this launch; see [KatalystAotExtension.scanPackages]. */
    abstract val scanPackages: ListProperty<String>
}
