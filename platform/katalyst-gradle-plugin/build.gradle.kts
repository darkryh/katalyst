import org.gradle.api.attributes.Usage

plugins {
    `java-gradle-plugin`
    id("io.github.darkryh.katalyst.conventions.common")
}

// Consumer-facing Gradle plugin. Applying `id("io.github.darkryh.katalyst")` in an application
// build applies the Kotlin JVM plugin, the kotlinx.serialization plugin and the `application`
// plugin, so a Katalyst app never has to wire Ktor/Exposed/serialization plugins itself — those
// libraries arrive transitively through the katalyst-* starters.
//
// Reuses the base convention plugin for identical group/version, signing, POM and Maven Central
// publishing as every other module. `java-gradle-plugin` adds the plugin marker publication, which
// vanniktech publishes alongside the main artifact.

dependencies {
    // Bundled so KatalystPlugin can apply these plugins by id in the consumer build. They live on
    // the plugin's runtime classpath; the consumer never declares them.
    implementation(libs.kotlin.gradle.plugin)
    implementation(libs.kotlin.serialization.gradle.plugin)
    // Keep the AOT DSL and task types visible to callers that compile against the umbrella artifact.
    // TestKit also includes this project's .aot descriptor in plugin-under-test metadata.
    api(projects.katalystAotGradlePlugin)
}

// The functional tests build real fixture applications with Gradle TestKit. A fixture links the framework runtime
// from these project artifacts (one file path per line), so the tests need no published version.
val fixtureRuntime = configurations.create("fixtureRuntime") {
    isCanBeConsumed = false
    isCanBeResolved = true
    attributes.attribute(
        Usage.USAGE_ATTRIBUTE,
        objects.named(Usage::class.java, Usage.JAVA_RUNTIME),
    )
}
val fixtureTesting = configurations.create("fixtureTesting") {
    isCanBeConsumed = false
    isCanBeResolved = true
    attributes.attribute(
        Usage.USAGE_ATTRIBUTE,
        objects.named(Usage::class.java, Usage.JAVA_RUNTIME),
    )
}
val fixtureCompanion = configurations.create("fixtureCompanion") {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
    attributes.attribute(
        Usage.USAGE_ATTRIBUTE,
        objects.named(Usage::class.java, Usage.JAVA_RUNTIME),
    )
}
val fixtureScheduler = configurations.create("fixtureScheduler") {
    isCanBeConsumed = false
    isCanBeResolved = true
    attributes.attribute(
        Usage.USAGE_ATTRIBUTE,
        objects.named(Usage::class.java, Usage.JAVA_RUNTIME),
    )
}

dependencies {
    testImplementation(gradleTestKit())
    testImplementation(projects.katalystDiscoveryModel)
    fixtureRuntime(projects.katalystStarterWeb)
    fixtureRuntime(projects.katalystStarterEngineCio)
    fixtureRuntime(projects.katalystStarterPersistence)
    fixtureTesting(projects.katalystStarterTest)
    fixtureScheduler(projects.katalystScheduler)
    fixtureCompanion(projects.katalystSchedulerAot)
}

val fixtureClasspath = tasks.register("fixtureClasspath") {
    val runtime = files(fixtureRuntime)
    val scheduler = files(fixtureScheduler)
    val testing = files(fixtureTesting)
    val companion = files(fixtureCompanion)
    val companionVersion = project.version.toString()
    val directory = layout.buildDirectory.dir("fixture")
    inputs.files(runtime, scheduler, testing, companion)
    inputs.property("companionVersion", companionVersion)
    outputs.dir(directory)
    doLast {
        val out = directory.get().asFile.apply { mkdirs() }
        out.resolve("runtime.txt").writeText(runtime.files.joinToString("\n") { it.absolutePath })
        out.resolve("testing.txt").writeText(testing.files.joinToString("\n") { it.absolutePath })
        out.resolve("companion.txt").writeText(companionVersion + "\n" + companion.singleFile.absolutePath)
        out.resolve("scheduler.txt").writeText(scheduler.files.joinToString("\n") { it.absolutePath })
    }
}

tasks.test {
    dependsOn(fixtureClasspath)
    val fixtures = layout.buildDirectory.dir("fixture")
    systemProperty("katalyst.fixture.directory", fixtures.get().asFile.absolutePath)
    systemProperty("katalyst.fixture.gradleUserHome", gradle.gradleUserHomeDir.absolutePath)
    // The TestKit builds run on the JDK that runs this build.
    systemProperty("katalyst.fixture.javaHome", System.getProperty("java.home"))
    maxHeapSize = "1g"
}

gradlePlugin {
    plugins {
        create("katalyst") {
            id = "io.github.darkryh.katalyst"
            implementationClass = "io.github.darkryh.katalyst.gradle.KatalystPlugin"
            displayName = "Katalyst"
            description = "Applies the Kotlin, kotlinx.serialization and application plugins a " +
                "Katalyst application needs, so consumer builds never wire Ktor/Exposed/" +
                "serialization plugins themselves."
        }
        create("katalystLibrary") {
            id = "io.github.darkryh.katalyst.library"
            implementationClass = "io.github.darkryh.katalyst.gradle.KatalystLibraryPlugin"
            displayName = "Katalyst Library"
            description = "Configures a Kotlin JVM library and links its Katalyst test plans."
        }
    }
}
