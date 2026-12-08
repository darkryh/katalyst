plugins {
    id("io.github.darkryh.katalyst.conventions.common")
}

dependencies {
    api(projects.katalystConventions)
    // Class-file reading shared by the build-side scheduler contributor and the runtime scheduler's dynamic path.
    implementation(libs.asm)
}
