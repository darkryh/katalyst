import com.vanniktech.maven.publish.JavadocJar
import com.vanniktech.maven.publish.KotlinJvm

plugins {
    kotlin("jvm")
    id("io.github.darkryh.katalyst.conventions.kotlin-compatibility")
    // Dispatch runs on the Jetpack Compose runtime, so the Compose compiler plugin is required to
    // compile @Composable functions in this module.
    id("org.jetbrains.kotlin.plugin.compose") version "2.5.0"
    // @Serializable NavKey routes need the kotlinx.serialization compiler plugin to generate
    // serializers so the Dispatch back stack can save/restore and content-key each route.
    kotlin("plugin.serialization") version "2.5.0"
    application
    // Published so `katalyst-starter-core` can carry the embedded inspector as a default
    // runtimeOnly dependency — external (Central-only) consumers need the artifact to resolve.
    id("com.vanniktech.maven.publish")
    id("io.github.darkryh.katalyst.conventions.remote-signing") apply false
}

// Explicit coordinates (the base convention plugin is not applied here) so composite builds can
// substitute `io.github.darkryh.katalyst:katalyst-tui` with this project — that is how a backend
// gets the embedded inspector on its runtime classpath.
group = "io.github.darkryh.katalyst"
version = providers.gradleProperty("katalystVersion").get()

kotlin {
    jvmToolchain(25)
}

val moduleName = project.name

mavenPublishing {
    configure(KotlinJvm(javadocJar = JavadocJar.Empty(), sourcesJar = true))
    publishToMavenCentral(automaticRelease = true)
    signAllPublications()
    project.pluginManager.apply("io.github.darkryh.katalyst.conventions.remote-signing")

    coordinates(groupId = group.toString(), artifactId = moduleName, version = version.toString())

    pom {
        name.set("Katalyst - $moduleName")
        description.set("Katalyst module: $moduleName")
        url.set("https://github.com/darkryh/katalyst")

        licenses {
            license {
                name.set("Apache License 2.0")
                url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
            }
        }

        scm {
            url.set("https://github.com/darkryh/katalyst")
            connection.set("scm:git:git://github.com/darkryh/katalyst.git")
            developerConnection.set("scm:git:ssh://github.com/darkryh/katalyst.git")
        }

        developers {
            developer {
                id.set("Darkryh")
                name.set("Xavier Alexander Torres Calderón")
                email.set("alex_torres-xc@hotmail.com")
            }
        }
    }
}

application {
    mainClass = "io.github.darkryh.katalyst.tui.MainKt"
}

dependencies {
    // Shared telemetry wire contract (model serializers are generated in -model).
    implementation(projects.katalystTelemetryModel)

    // KatalystFeature contract for EmbeddedTuiFeature: when a backend puts katalyst-tui on its
    // classpath, KatalystApplicationBuilder reflectively loads the feature and the TUI becomes the
    // console (real TTY) or logs a how-to warning (IDE Run window / service). katalyst-di has no
    // compile edge back to this module, so there is no cycle.
    implementation(projects.katalystDi)
    implementation(libs.slf4j.api)
    // Compile-only: ConsoleHold swaps logback's console appenders while the inspector owns the
    // terminal. It is only touched after a runtime check, so other SLF4J bindings keep working.
    compileOnly(libs.logback)

    // Dispatch terminal UI (io.github.darkryh:dispatch-*, consumed from mavenLocal).
    // dispatch-core holds the DispatchApplication entry point; widgets pulls dispatch-runtime.
    implementation(libs.dispatch.core)
    implementation(libs.dispatch.widgets)
    implementation(libs.dispatch.navigation)
    implementation(libs.dispatch.viewmodel)
    implementation(libs.dispatch.layout)
    implementation(libs.dispatch.lifecycle)

    // Attach client: read GET /snapshot and WS /stream from a running backend's loopback transport.
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.cio)
    implementation(libs.ktor.client.websockets)

    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.core)

    // ── Testing ──────────────────────────────────────────────────────────────────────────────
    // This module does NOT apply the base convention plugin (see the coordinates comment above), so
    // the JUnit Platform, the test dependencies and the tag exclusion are all wired by hand here.
    // Without `useJUnitPlatform()` below, Gradle's Test task defaults to JUnit 4 and every JUnit 5
    // test in this module is silently NOT executed while the build still reports success — the
    // exact "green suite, untested code" failure this test suite exists to prevent.
    testImplementation(kotlin("test"))
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.junit.platform.launcher)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.ktor.server.cio)
    testImplementation(libs.ktor.server.web.sockets)
    // An SLF4J binding on the test classpath so tests can assert on log output via ListAppender.
    testImplementation(libs.logback)
    // NativeMetadataTest reads the metadata of these modules and loads the types it names.
    testRuntimeOnly(projects.katalystTelemetry)
    testRuntimeOnly(projects.katalystStarterCore)
    testRuntimeOnly(projects.katalystKtorEngineNetty)
    testRuntimeOnly(projects.katalystKtorEngineJetty)
    testRuntimeOnly(libs.h2)
    testRuntimeOnly(libs.postgresql)
}

tasks.withType<Test>().configureEach {
    // Mirrors BaseConventionPlugin's gate for the modules that DO apply the convention plugin.
    // `tty` is reserved for suites needing a real terminal; nothing in CI may require one.
    useJUnitPlatform { excludeTags("tty") }
    testLogging { events("passed", "skipped", "failed") }
}
