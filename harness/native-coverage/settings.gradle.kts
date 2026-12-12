// Standalone build. Both the plugin marker and framework artifacts come from the isolated repository.
pluginManagement {
    repositories {
        mavenLocal()
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositories {
        mavenLocal()
        mavenCentral()
        google() // the TUI inspector in katalyst-starter-observability
    }
}

rootProject.name = "native-coverage"
include("model", "app")
