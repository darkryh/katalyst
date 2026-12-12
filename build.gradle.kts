plugins {
    kotlin("jvm") version "2.5.0" apply false
    id("io.ktor.plugin") version "3.6.2" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.5.0" apply false
    // Loaded here with `apply false` so the vanniktech plugin's classes (and its shared
    // MavenCentralBuildService) resolve in the root classloader scope. The base convention plugin
    // applies it per-module; without this, each sibling module loads the build service in its own
    // scope, causing "Cannot set the value of task property 'buildService'" on Gradle 9.x.
    id("com.vanniktech.maven.publish") version "0.37.0" apply false
    id("org.jetbrains.kotlinx.kover") version "0.9.11"
    // Public/binary API tracking for the published library (Phase 6). `apiDump` snapshots the API
    // into committed `<module>/api/*.api` files; CI runs `apiCheck` to fail any unintended change.
    id("org.jetbrains.kotlinx.binary-compatibility-validator") version "0.18.2"
}

apiValidation {
    // Declarations annotated with these markers are framework-internal infrastructure that must be
    // `public` for cross-module visibility but are excluded from the committed public API surface.
    nonPublicMarkers += "io.github.darkryh.katalyst.core.annotation.KatalystInternalApi"
    nonPublicMarkers += "io.github.darkryh.katalyst.transactions.InternalTransactionApi"

    // Exclude aggregator / test-helper / sample modules from public API tracking — most of these
    // ARE published to Maven Central (starters, testing-core/ktor, the BOM);
    // they're thin dependency bundles or non-library artifacts with no meaningful API surface
    // to snapshot. The TUI and repository-only verification projects are unpublished.
    ignoredProjects += listOf(
        "memory-profile",
        "database-test-support",
        // The terminal-UI inspector is a runnable application, not a published library.
        "katalyst-tui",
        "katalyst-testing-core",
        "katalyst-testing-ktor",
        "katalyst-starter-test",
        "katalyst-bom",
        "katalyst-starter-core",
        "katalyst-starter-web",
        "katalyst-starter-persistence",
        "katalyst-starter-migrations",
        "katalyst-starter-scheduler",
        "katalyst-starter-websockets",
        "katalyst-starter-observability",
        "katalyst-starter-engine-netty",
        "katalyst-starter-engine-jetty",
        "katalyst-starter-engine-cio",
        "katalyst-aot",
        "katalyst-aot-spi",
        "katalyst-scheduler-aot",
        "katalyst-discovery-model",
    )
}

// The validator's isolated worker defaults to ASM 9.6, which cannot read Java 25 class files.
val apiValidatorAsmVersion = libs.versions.asm.get()
subprojects {
    configurations.configureEach {
        if (name == "bcv-rt-jvm-cp-resolver") {
            resolutionStrategy.force(
                "org.ow2.asm:asm:$apiValidatorAsmVersion",
                "org.ow2.asm:asm-tree:$apiValidatorAsmVersion",
            )
        }
    }
}

tasks.register("memoryBaseline") {
    group = "verification"
    description = "Runs the canonical full-backend memory validation workload"
    dependsOn(":memory-profile:memoryBaseline")
}

val starterBoundaries = mapOf(
    ":katalyst-starter-core" to setOf("katalyst-migrations", "katalyst-scheduler", "katalyst-websockets"),
    ":katalyst-starter-web" to setOf("katalyst-migrations", "katalyst-scheduler", "katalyst-websockets"),
    ":katalyst-starter-persistence" to setOf("katalyst-migrations", "katalyst-scheduler", "katalyst-websockets"),
    ":katalyst-starter-migrations" to setOf("katalyst-scheduler", "katalyst-websockets"),
    ":katalyst-starter-scheduler" to setOf("katalyst-migrations", "katalyst-websockets"),
    ":katalyst-starter-websockets" to setOf("katalyst-migrations", "katalyst-scheduler"),
    // Engine starters must carry exactly one engine — neither the other two Ktor engine
    // artifacts nor any optional feature module may leak in.
    ":katalyst-starter-engine-netty" to setOf(
        "ktor-server-jetty-jakarta-jvm", "ktor-server-cio-jvm",
        "katalyst-migrations", "katalyst-scheduler", "katalyst-websockets",
    ),
    ":katalyst-starter-engine-jetty" to setOf(
        "ktor-server-netty-jvm", "ktor-server-cio-jvm",
        "katalyst-migrations", "katalyst-scheduler", "katalyst-websockets",
    ),
    ":katalyst-starter-engine-cio" to setOf(
        "ktor-server-netty-jvm", "ktor-server-jetty-jakarta-jvm",
        "katalyst-migrations", "katalyst-scheduler", "katalyst-websockets",
    ),
)

val starterBoundaryChecks = starterBoundaries.map { (projectPath, forbiddenModules) ->
    val starterName = projectPath.removePrefix(":")
    evaluationDependsOn(projectPath)
    val runtimeClasspath = project(projectPath).configurations.named("runtimeClasspath")

    tasks.register(
        "validate${
            starterName.split('-').joinToString("") { it.replaceFirstChar(Char::uppercase) }
        }Boundary"
    ) {
        group = "verification"
        description = "Verifies optional feature modules do not leak into $starterName"
        inputs.files(runtimeClasspath)
            .withPropertyName("runtimeClasspath")
            .withNormalizer(ClasspathNormalizer::class.java)

        doLast {
            val leakedModules = forbiddenModules.filter { module ->
                inputs.files.files.any { artifact ->
                    artifact.name == "$module.jar" || artifact.name.startsWith("$module-")
                }
            }
            check(leakedModules.isEmpty()) {
                "$projectPath leaks optional modules: ${leakedModules.sorted().joinToString()}"
            }
        }
    }
}

tasks.register("validateStarterBoundaries") {
    group = "verification"
    description = "Verifies optional feature modules do not leak into unrelated starters"
    dependsOn(starterBoundaryChecks)
}

// ---------------------------------------------------------------------------
// Aggregated code coverage (Kover)
//
// The root project aggregates coverage across every published library module so
// `./gradlew koverXmlReport` / `koverHtmlReport` produce a single repo-wide report and
// `./gradlew koverVerify` enforces a minimum floor in CI.
//
// The floor is a RATCHET: raise `coverageFloorPercent` whenever coverage climbs so it
// can never regress. It starts intentionally low to reflect today's baseline — see
// TESTING_STRATEGY.md (Phase 0) for the plan to grow per-module floors on the critical
// modules (di, transactions, persistence, scheduler).
// ---------------------------------------------------------------------------
val coverageFloorPercent = 50

dependencies {
    // Aggregate coverage from the core library modules (test-only/helper modules excluded).
    kover(project(":katalyst-core"))
    kover(project(":katalyst-di"))
    kover(project(":katalyst-koin-bean"))
    kover(project(":katalyst-persistence"))
    kover(project(":katalyst-transactions"))
    kover(project(":katalyst-migrations"))
    kover(project(":katalyst-events"))
    kover(project(":katalyst-events-bus"))
    kover(project(":katalyst-scheduler"))
    kover(project(":katalyst-websockets"))
    kover(project(":katalyst-ktor"))
    kover(project(":katalyst-config-provider"))
    kover(project(":katalyst-config-yaml"))
    kover(project(":katalyst-config-spi"))
}

kover {
    reports {
        total {
            verify {
                rule {
                    minBound(coverageFloorPercent)
                }
            }
        }
    }
}
