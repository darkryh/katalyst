plugins {
    kotlin("jvm")
    application
}

kotlin {
    jvmToolchain(25)
}

application {
    mainClass = "io.github.darkryh.katalyst.memory.MemoryValidationRunnerKt"
}

tasks.test {
    useJUnitPlatform()
}

dependencies {
    testImplementation(kotlin("test"))
}

// Resolved from the repository root, not by directory depth: this module has moved once already
// (root -> harness/) and a relative "../samples" silently breaks on the next move.
val samplesDir = rootProject.layout.projectDirectory.dir("samples")
val sampleInstallDir = samplesDir.dir("katalyst-example/build/install/katalyst-example")
val prepareSample = tasks.register<Exec>("prepareSample") {
    workingDir(samplesDir)
    commandLine("./gradlew", "--no-daemon", "--console=plain", ":katalyst-example:installDist")
}

tasks.named<JavaExec>("run") {
    dependsOn(prepareSample)
    args(
        "--mode=${providers.gradleProperty("memory.mode").getOrElse("baseline")}",
        "--sample-dir=${sampleInstallDir.asFile.absolutePath}",
    )
}

tasks.register<JavaExec>("memoryBaseline") {
    group = "verification"
    description = "Runs the full-backend memory validation workload"
    dependsOn(prepareSample)
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass = application.mainClass
    args(
        "--mode=${providers.gradleProperty("memory.mode").getOrElse("baseline")}",
        "--sample-dir=${sampleInstallDir.asFile.absolutePath}",
    )
}

// Fresh-JVM startup benchmark: ./gradlew publishToMavenLocal first (the sample resolves Katalyst
// from ~/.m2), then
//   ./gradlew :memory-profile:startupBenchmark -Pstartup.runs=20 [-Pstartup.warmup=2] [-Pstartup.jvmOpts="..."]
// Results land in build/startup/<timestamp>/ (runs.csv, summary.json, summary.md, per-run logs).
tasks.register<JavaExec>("startupBenchmark") {
    group = "verification"
    description = "Launches the installed sample N times in fresh JVMs and reports startup phase timings"
    dependsOn(prepareSample)
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass = application.mainClass
    args(
        "--mode=startup",
        "--sample-dir=${sampleInstallDir.asFile.absolutePath}",
        "--runs=${providers.gradleProperty("startup.runs").getOrElse("20")}",
        "--warmup=${providers.gradleProperty("startup.warmup").getOrElse("2")}",
        "--jvm-opts=${providers.gradleProperty("startup.jvmOpts").getOrElse("")}",
    )
}
