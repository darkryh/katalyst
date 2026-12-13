plugins {
    id("io.github.darkryh.katalyst")
    id("org.graalvm.buildtools.native")
    id("com.gradleup.shadow") version "9.2.1"
}

/** One engine per image: `-Pengine=netty` (default), `cio` or `jetty`. */
val engine = providers.gradleProperty("engine").getOrElse("netty")

/** The Jetty image is an ordinary one, as users build it. Shared metadata that Jetty needs does not load in a strict build. */
val strict = engine != "jetty"

val netty = "4.2.20.Final"

application { mainClass = "com.example.coverage.MainKt" }
kotlin.sourceSets.main { kotlin.srcDir("src/$engine/kotlin") }

// CIO serves HTTP/1.1 only. Keep the same profile and database configuration for all engines.
tasks.processResources {
    inputs.property("engine", engine)
    if (engine == "cio") filesMatching("application.yaml") {
        filter { line: String ->
            line.takeUnless { it.trimStart().substringBefore(':') in setOf("sslPort", "enableHttp2", "enableH2c") }
        }
    }
}

dependencies {
    implementation(project(":model"))
    for (starter in listOf("web", "engine-$engine", "migrations", "websockets", "observability")) {
        implementation("io.github.darkryh.katalyst:katalyst-starter-$starter")
    }
    implementation("ch.qos.logback:logback-classic:1.6.8") // custom appender and converter
    runtimeOnly("com.mysql:mysql-connector-j:8.4.0")
    runtimeOnly("org.mariadb.jdbc:mariadb-java-client:3.5.8")
    if (engine == "netty") {
        // Netty's native transports are optional. Their JNI libraries come in one JAR per platform.
        implementation("io.netty:netty-transport-classes-epoll:$netty")
        implementation("io.netty:netty-transport-classes-kqueue:$netty")
        for (platform in listOf("epoll:$netty:linux", "kqueue:$netty:osx")) {
            for (architecture in listOf("aarch_64", "x86_64")) {
                runtimeOnly("io.netty:netty-transport-native-$platform-$architecture")
            }
        }
    }
    testImplementation("io.github.darkryh.katalyst:katalyst-starter-test")
}

// Only the strict Netty build failed in MathUtils.generateAlternativeSeed ("unpublished allocations" on
// GraalVM 25.0.4). Keep H2 in the strict CIO image. native-smoke also exercises H2 at run time.
if (engine == "netty") configurations.runtimeClasspath { exclude(group = "com.h2database", module = "h2") }

tasks.test { useJUnitPlatform() }

tasks.shadowJar {
    duplicatesStrategy = DuplicatesStrategy.INCLUDE
    mergeServiceFiles()
    filesNotMatching("META-INF/services/**") { duplicatesStrategy = DuplicatesStrategy.EXCLUDE }
    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA")
    manifest.attributes["Multi-Release"] = "true"
}

graalvmNative {
    // Strict builds reject shared metadata that names members this JDK or library version does not have.
    // The inspector does not use JNA in an image, and the MySQL driver uses protobuf only for the X protocol.
    if (strict) metadataRepository {
        excludedModules.addAll("net.java.dev.jna:jna", "com.google.protobuf:protobuf-java")
    }
    binaries.named("main") {
        imageName = "coverage-$engine"
        if (strict) buildArgs.add("--exact-reachability-metadata")
    }
}
