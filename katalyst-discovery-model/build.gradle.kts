plugins {
    id("io.github.darkryh.katalyst.conventions.common")
}

dependencies {
    api(projects.katalystConventions)
    implementation(libs.asm)
}
