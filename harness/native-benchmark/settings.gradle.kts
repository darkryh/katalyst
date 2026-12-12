pluginManagement {
    repositories {
        exclusiveContent {
            forRepository { mavenLocal() }
            filter { includeGroupByRegex("io[.]github[.]darkryh[.]katalyst.*") }
        }
        gradlePluginPortal()
        mavenCentral()
    }
}
dependencyResolutionManagement {
    repositories {
        exclusiveContent {
            forRepository { mavenLocal() }
            filter { includeGroupByRegex("io[.]github[.]darkryh[.]katalyst.*") }
        }
        mavenCentral()
    }
}
rootProject.name = "bench"
