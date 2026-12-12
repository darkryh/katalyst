import org.gradle.api.artifacts.component.ModuleComponentIdentifier

plugins {
    `java-gradle-plugin`
    id("io.github.darkryh.katalyst.conventions.common")
}

dependencies {
    implementation(projects.katalystAot)
    implementation(projects.katalystDiscoveryModel)
    compileOnly("org.graalvm.buildtools:native-gradle-plugin:1.1.21")
}

gradlePlugin {
    plugins {
        create("katalystAot") {
            id = "io.github.darkryh.katalyst.aot"
            implementationClass = "io.github.darkryh.katalyst.gradle.KatalystAotPlugin"
            displayName = "Katalyst AOT"
            description = "Links the Katalyst boot plan for an existing JVM build."
        }
    }
}

val kotlinGradlePlugins = configurations.runtimeClasspath.get().incoming.artifacts.resolvedArtifacts.map { artifacts ->
    artifacts.mapNotNull { it.id.componentIdentifier as? ModuleComponentIdentifier }
        .filter { it.group == "org.jetbrains.kotlin" && it.module in setOf("kotlin-gradle-plugin", "kotlin-serialization") }
        .map { it.displayName }
        .distinct()
        .sorted()
}
val checkRuntimeDependencies = tasks.register("checkRuntimeDependencies") {
    group = "verification"
    description = "Verifies that the standalone AOT plugin runtime does not include Kotlin Gradle plugins."
    val pluginModules = kotlinGradlePlugins
    inputs.property("kotlinGradlePlugins", pluginModules)
    doLast {
        val leakedPlugins = pluginModules.get()
        check(leakedPlugins.isEmpty()) { "The standalone AOT plugin includes Kotlin Gradle plugins: $leakedPlugins" }
    }
}
tasks.check {
    dependsOn(checkRuntimeDependencies)
}
