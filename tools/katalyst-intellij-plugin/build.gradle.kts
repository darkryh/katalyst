import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType
import org.jetbrains.intellij.platform.gradle.TestFrameworkType

plugins {
    kotlin("jvm") version "2.5.0"
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = "io.github.darkryh.katalyst"
// The released version comes from the `plugin-v*` git tag (set by the release workflow via
// PLUGIN_VERSION); falls back to a dev version for local builds.
version = (System.getenv("PLUGIN_VERSION") ?: "0.3.0").removePrefix("plugin-v").removePrefix("v")

repositories {
    // mavenLocal first so a not-yet-published framework version (e.g. publishToMavenLocal during
    // development) resolves for the conventions test; CI uses the released artifact on Central.
    mavenLocal()
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

// The framework version this plugin release is aligned with. PluginDiscoveryConventionsTest checks the
// vendored contract against exactly this version, so a future framework rename that isn't mirrored
// here fails the build.
val katalystVersion = "1.0.0-alpha02"

// The canonical katalyst-conventions jar, resolved on its OWN configuration so its newer Kotlin
// metadata never reaches the plugin's (older, 2.0) Kotlin compile classpath — which would reject it
// at the .kotlin_module level. The conventions test loads this jar in an isolated classloader at runtime.
val katalystConventions: Configuration by configurations.creating { isTransitive = false }

// The plugin recognises Katalyst entrypoints in the editor (PSI) and consumes the
// katalyst-graph.json written by the build-time linker for deeper, whole-app features. It targets
// IntelliJ IDEA Community and (because Android Studio ships the same platform + Kotlin plugin)
// Android Studio.
dependencies {
    intellijPlatform {
        // 2024.2 baseline keeps us compatible with current IDEA and recent Android Studio builds.
        intellijIdeaCommunity("2024.2")
        // Kotlin PSI + the unused-symbol inspection we hook into. Bundled in every IDEA/AS install.
        bundledPlugin("org.jetbrains.kotlin")
        // Java PSI (PsiClass/PsiMethod/PsiType) — used via Kotlin light classes/methods in
        // KatalystPsi. Both IntelliJ IDEA and Android Studio bundle it. Declared so the plugin
        // verifier is satisfied and the dependency resolves at runtime.
        bundledPlugin("com.intellij.java")

        testFramework(TestFrameworkType.Platform)
    }

    // IntelliJ Platform Gradle Plugin 2.x no longer contributes JUnit 4 to the test classpath
    // transitively through testFramework(TestFrameworkType.Platform); it must be declared
    // explicitly. Without it every test source file fails to compile ("Unresolved reference
    // 'junit'"), which went unnoticed because plugin-ci.yml only runs on plugin/conventions changes.
    testImplementation("junit:junit:4.13.2")

    // Canonical discovery contract for the conventions test — kept off the compile classpath (see above).
    katalystConventions("io.github.darkryh.katalyst:katalyst-conventions:$katalystVersion")

    // The graph schema is intentionally vendored as plain Kotlin DTOs in this build (see
    // graph/GraphDocument.kt) to keep the plugin a self-contained composite build. It mirrors
    // io.github.darkryh.katalyst.analysis.export.GraphDocument.
}

intellijPlatform {
    pluginConfiguration {
        id = "io.github.darkryh.katalyst.idea"
        name = "Katalyst Support"
        version = project.version.toString()

        ideaVersion {
            sinceBuild = "242"
            untilBuild = provider { null } // do not pin an upper bound for 1.0
        }
    }

    // Plugin signing for CI releases. The certificate chain and (unencrypted) private key are read
    // from the environment (GitHub Actions secrets) as PEM *content* — nothing is committed. The key
    // is unencrypted, so no password is configured. See PUBLISHING.md and release-plugin.yml.
    signing {
        certificateChain = providers.environmentVariable("CERTIFICATE_CHAIN")
        privateKey = providers.environmentVariable("PRIVATE_KEY")
    }

    // Publishing to the JetBrains Marketplace. The token is read from the environment only.
    // Use the "default" channel for stable releases; "beta"/"eap" for pre-releases.
    publishing {
        token = providers.environmentVariable("PUBLISH_TOKEN")
        channels = providers.environmentVariable("PUBLISH_CHANNEL")
            .map { listOf(it) }
            .orElse(listOf("default"))
    }

    // `verifyPlugin` runs the IntelliJ Plugin Verifier against explicit, released IDE builds — this
    // catches K2/API-compatibility regressions. Pinned (not recommended()) so verification is
    // deterministic and never trips over an unreleased EAP build.
    pluginVerification {
        ides {
            create(IntelliJPlatformType.IntellijIdeaCommunity, "2024.2")
            create(IntelliJPlatformType.IntellijIdeaCommunity, "2024.3")
        }
    }
}

kotlin {
    // Target the Java runtime bundled with the supported IntelliJ 2024.2 baseline.
    jvmToolchain(21)
}

// IntelliJ platform tests (BasePlatformTestCase) run on JUnit4, not the JUnit Platform.
tasks.test {
    useJUnit()
    // Hand the conventions test the canonical conventions jar to load in an isolated classloader.
    // Captured as a ConfigurableFileCollection: a Provider derived from Configuration.elements
    // still drags the Configuration object into the cached closure and fails configuration-cache
    // serialization ("error writing value of type DefaultLegacyConfiguration"); a file collection
    // is the documented cache-safe carrier and resolves lazily at execution time.
    val conventionsJar = objects.fileCollection().from(katalystConventions)
    inputs.files(conventionsJar).withPropertyName("katalystConventions")
    jvmArgumentProviders.add(CommandLineArgumentProvider {
        listOf("-Dkatalyst.conventions.jar=${conventionsJar.singleFile.absolutePath}")
    })
}
