// Share the convention plugin's Kotlin classloader across all four projects.
plugins {
    id("multimodule.katalyst-jvm") apply false
}
