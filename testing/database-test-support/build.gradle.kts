// Internal to repository tests, including the standalone samples build.
plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    jvmToolchain(25)
}

dependencies {
    implementation(libs.junit.jupiter.api)
    implementation(libs.testcontainers.postgresql)
    implementation(libs.testcontainers.mysql)
    implementation(libs.testcontainers.mariadb)
    runtimeOnly(libs.postgresql)
    runtimeOnly(libs.mysql.connector)
    runtimeOnly(libs.mariadb.connector)
}
