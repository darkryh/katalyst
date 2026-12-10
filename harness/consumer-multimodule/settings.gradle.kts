pluginManagement {
    includeBuild("build-logic")
    repositories {
        exclusiveContent {
            forRepository { mavenLocal() }
            filter { includeGroup("io.github.darkryh.katalyst") }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        exclusiveContent {
            forRepository { mavenLocal() }
            filter { includeGroup("io.github.darkryh.katalyst") }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

rootProject.name = "consumer-multimodule"
include("core", "feature", "app", "e2e")
