plugins {
    id("io.github.darkryh.katalyst.conventions.common")
}

// Build-time only: the contract an optional module's AOT companion implements. Never on an application's runtime classpath.
dependencies {
    api(projects.katalystDiscoveryModel)
    api(libs.asm)
    api("org.ow2.asm:asm-tree:${libs.versions.asm.get()}")
    api(kotlin("metadata-jvm"))
}
