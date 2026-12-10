import org.gradle.accessors.dm.LibrariesForLibs

plugins {
    `kotlin-dsl`
}

kotlin {
    jvmToolchain(25)
}

val libs = the<LibrariesForLibs>()

dependencies {
    implementation(libs.kotlin.gradle.plugin)
    implementation(libs.kover.gradle.plugin)
    implementation(libs.vanniktech.maven.publish)
}

gradlePlugin {
    plugins {
        register("katalystRemoteSigning") {
            id = "io.github.darkryh.katalyst.conventions.remote-signing"
            implementationClass = "io.github.darkryh.katalyst.buildlogic.RemoteSigningPlugin"
        }
        register("katalystBase") {
            id = "io.github.darkryh.katalyst.conventions.base"
            implementationClass = "io.github.darkryh.katalyst.buildlogic.BaseConventionPlugin"
        }
        register("katalystKotlinCompatibility") {
            id = "io.github.darkryh.katalyst.conventions.kotlin-compatibility"
            implementationClass = "io.github.darkryh.katalyst.buildlogic.KotlinCompatibilityConventionPlugin"
        }
        register("katalystCommon") {
            id = "io.github.darkryh.katalyst.conventions.common"
            implementationClass = "io.github.darkryh.katalyst.buildlogic.CommonConventionPlugin"
        }
        register("katalystKtorServer") {
            id = "io.github.darkryh.katalyst.conventions.ktor-server"
            implementationClass = "io.github.darkryh.katalyst.buildlogic.KtorServerConventionPlugin"
        }
        register("katalystPersistence") {
            id = "io.github.darkryh.katalyst.conventions.persistence"
            implementationClass = "io.github.darkryh.katalyst.buildlogic.PersistenceConventionPlugin"
        }
        register("katalystScheduler") {
            id = "io.github.darkryh.katalyst.conventions.scheduler"
            implementationClass = "io.github.darkryh.katalyst.buildlogic.SchedulerConventionPlugin"
        }
        register("katalystTestPlans") {
            id = "io.github.darkryh.katalyst.conventions.test-plans"
            implementationClass = "io.github.darkryh.katalyst.buildlogic.TestPlansConventionPlugin"
        }
        register("katalystTesting") {
            id = "io.github.darkryh.katalyst.conventions.testing"
            implementationClass = "io.github.darkryh.katalyst.buildlogic.TestingConventionPlugin"
        }
    }
}
