package io.github.darkryh.katalyst.gradle

import org.gradle.api.Action
import org.gradle.api.Named
import org.gradle.api.NamedDomainObjectContainer
import org.gradle.api.logging.Logging
import org.gradle.api.model.ObjectFactory
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.JavaExec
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
     * Package roots covered by test plans and JavaExec tasks registered via [link]. The default covers the
     * project's classes and project dependencies on each task's runtime classpath. Set this to replace that
     * coverage, for example to include fixtures from external modules or exclude packages from the plan.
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

    /** Version alignment supplied by the application and library convention plugins. */
    val dependencyManagement: KatalystDependencyManagement = objects.newInstance(KatalystDependencyManagement::class.java)

    /** Configures automatic platform import. Standalone AOT builds supply their own platform. */
    fun dependencyManagement(action: Action<KatalystDependencyManagement>) = action.execute(dependencyManagement)

    internal var enableNative: () -> Unit = {}

    /** Native settings for Java and Groovy callers. */
    val native by lazy { objects.newInstance(KatalystNative::class.java) }

    /** Configures optional native image metadata. */
    fun native(action: Action<KatalystNative>) {
        action.execute(native)
        if (native.enabled.get()) enableNative()
    }

    internal val fatArchives = mutableListOf<TaskProvider<out AbstractArchiveTask>>()

    private val linkedExecs = linkedSetOf<TaskProvider<out JavaExec>>()
    private var linkRegistrationClosed = false

    internal fun closeLinkRegistration(): Set<TaskProvider<out JavaExec>> {
        linkRegistrationClosed = true
        return linkedExecs
    }

    /**
     * Attaches a test-style plan to a tool or seeder, linked against the task's classpath and Java launcher.
     * Call this while evaluating the build script. Use a test source set's runtime classpath to consume
     * unlinked application project dependencies.
     */
    fun link(task: TaskProvider<out JavaExec>) {
        if (linkRegistrationClosed) {
            Logging.getLogger(KatalystAotExtension::class.java).warn(
                "Katalyst AOT: '{}' was linked after the project was evaluated and has no boot plan; " +
                    "call katalyst.link while the build script is evaluated.", task.name,
            )
        } else {
            linkedExecs += task
        }
    }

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

/** Controls the regular Gradle platform imported by the Katalyst convention plugins. */
abstract class KatalystDependencyManagement {
    /** Disable when the build supplies its own version alignment. */
    abstract val enabled: Property<Boolean>
}
