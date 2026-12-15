package io.github.darkryh.katalyst.gradle

import org.gradle.api.Action
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.model.ObjectFactory
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import javax.inject.Inject

/** Collector used in both PGO images. GraalVM checks platform and distribution support. */
enum class NativeGarbageCollector {
    /** Use the native-image default, or the collector specified on the main binary. */
    DEFAULT,
    /** Single-threaded collection with a small footprint. */
    SERIAL,
    /** Concurrent and parallel collection on supported GraalVM targets. */
    G1,
}

/** Opt-in profile-guided builds of the linked main application. */
@NativeReflectionDsl
abstract class NativePgo @Inject constructor(objects: ObjectFactory) {
    /** Existing .iprof files or task outputs. Can be combined with [training]. */
    abstract val profiles: ConfigurableFileCollection

    /** Select a collector without affecting the ordinary nativeCompile task. */
    abstract val garbageCollector: Property<NativeGarbageCollector>

    /** Additional native-image arguments common to both PGO builds, including compiler memory limits. */
    abstract val buildArgs: ListProperty<String>

    internal val train = objects.newInstance(NativeWorkload::class.java)
    internal val verify = objects.newInstance(NativeWorkload::class.java)
    internal var trains = false
    internal var verifies = false

    init {
        garbageCollector.convention(NativeGarbageCollector.DEFAULT)
    }

    /** Run a representative workload against a fresh instrumented image. */
    fun training(action: Action<NativeWorkload>) {
        trains = true
        action.execute(train)
    }

    /** Run independent acceptance checks against the final executable with nativeVerify. */
    fun verification(action: Action<NativeWorkload>) {
        verifies = true
        action.execute(verify)
    }
}

/** A local native application launch, optional external driver and optional fixed-rate HTTP load. */
@NativeReflectionDsl
abstract class NativeWorkload @Inject constructor(objects: ObjectFactory) {
    /** Loopback HTTP endpoint that returns a 2xx status when the application is ready. */
    abstract val readinessUrl: Property<String>

    /** Arguments appended after the binary's runtime arguments. */
    abstract val args: ListProperty<String>

    /** Environment overrides for the application only. */
    abstract val environment: MapProperty<String, String>

    /** Working directory for the application and driver. Defaults to the project directory. */
    abstract val workingDirectory: DirectoryProperty

    /** Executable and arguments, without shell splitting. A nonzero exit fails the task. */
    abstract val command: ListProperty<String>

    /** Environment overrides for the workload command only. */
    abstract val commandEnvironment: MapProperty<String, String>

    /** Seconds allowed to reach readiness, including startup. Defaults to 60. */
    abstract val startupSeconds: Property<Int>

    /** Maximum external command duration in seconds. Defaults to 300. */
    abstract val timeoutSeconds: Property<Int>

    /** Seconds allowed for graceful shutdown and profile flushing. Defaults to 30. */
    abstract val shutdownSeconds: Property<Int>

    internal val http = objects.newInstance(NativeLatency::class.java)
    internal var measures = false

    init {
        startupSeconds.convention(60)
        timeoutSeconds.convention(300)
        shutdownSeconds.convention(30)
    }

    /** Send fixed-rate GET requests after the command, failing on errors or a missed p99 target. */
    fun latency(action: Action<NativeLatency>) {
        measures = true
        action.execute(http)
    }
}

/** Parameters of a single fixed-rate HTTP workload on the same origin as the readiness endpoint. */
@NativeReflectionDsl
abstract class NativeLatency {
    /** Absolute path on the local server, optionally including a query. */
    abstract val path: Property<String>

    /** HTTP request headers for this workload. */
    abstract val headers: MapProperty<String, String>

    /** Target offered load, in requests per second. */
    abstract val requestsPerSecond: Property<Int>

    /** Seconds of unmeasured traffic before collecting samples. Defaults to 5. */
    abstract val warmupSeconds: Property<Int>

    /** Number of seconds of measured traffic. Defaults to 30. */
    abstract val durationSeconds: Property<Int>

    /** Maximum outstanding requests before the run fails as overloaded. Defaults to 64. */
    abstract val concurrency: Property<Int>

    /** Per-request timeout in seconds. Defaults to 10. */
    abstract val requestTimeoutSeconds: Property<Int>

    /** Optional upper bound on p99 in milliseconds. */
    abstract val maxP99Millis: Property<Int>

    init {
        warmupSeconds.convention(5)
        durationSeconds.convention(30)
        concurrency.convention(64)
        requestTimeoutSeconds.convention(10)
    }
}
