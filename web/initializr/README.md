# Katalyst Initializr

A browser-based project generator for **Katalyst**, written entirely in Kotlin (Kotlin/Wasm + Compose
Multiplatform) and served as static files from the same GitHub Pages site as the docs
(`/new/`). Pick a name, package and version, choose an engine and toggle the feature starters.
The browser assembles and downloads the project ZIP.

## What it generates

The generated project scales with the selection — only the chosen starters appear in `build.gradle.kts`,
the `Application.kt` bootstrap, and `application.yaml`, and each feature contributes a tiny working
demonstrator:

| Selection | Adds to the download |
|---|---|
| **always** | `starter-web`, a `/health` route, YAML config with dev/staging/prod overlays, a route smoke test |
| **web engine** (netty / jetty / cio — pick one) | the engine starter and `engine(…Server)` |
| **persistence** | `starter-persistence`, `database { fromConfiguration() }`, a `Note` table/entity/repository/route |
| **migrations** *(needs persistence)* | `starter-migrations` and `V1CreateNotes`, a checksummed SQL migration that owns the schema |
| **scheduler** | `starter-scheduler`, `enableScheduler()`, a `HeartbeatTask` |
| **websockets** | `starter-websockets`, `enableWebSockets()`, a `NotificationSocketRoutes` |
| **observability** | `starter-observability` **+ an executable `run.sh`** + a TUI-aware `logback.xml` |

Each project includes a route smoke
test, the Gradle wrapper distribution pin and YAML overlays for `dev`, `staging` and `prod`.
The Katalyst plugin links an AOT boot plan for both the application and its tests. The launcher uses
JDK 25, compact object headers and native access. HotSpot cache training is available as a separate
Gradle task. With observability selected, `run.sh` starts the installed launcher in the current
terminal and supports `--attach` and `--doctor`.

## Architecture

```
web/initializr/                     standalone Gradle build (NOT in the root settings.gradle.kts)
  src/commonMain/kotlin/.../
    model/        ProjectConfig, FeatureSelection, Derivation, ProjectConfigValidator   pure, JVM-tested
    template/     StarterTemplate (feature-aware, placeholdered)                         the app, as data
    generate/     ProjectGenerator ({{TOKEN}} + {{D}}->$ substitution)
    zip/          Crc32, ZipArchive (STORED, 0755 for run.sh), Base64                    pure-Kotlin zipping
  src/commonTest/kotlin/            GenerationTest, CapabilityTest, ModelTest            JVM and Wasm browser tests
  src/wasmJsMain/kotlin/.../
    Main.kt                         ComposeViewport entry
    ui/Theme.kt                     the indigo palette (light + dark), twin of the docs' Material scheme
    ui/ConfigurePanels.kt           identity, validation, engine and capability controls
    ui/Assembly.kt                  live code and file tree previews
    ui/InitializrApp.kt             top bar, two-pane console, action bar, generate→zip→download
    platform/Download.kt            the ONLY browser interop (data-URL anchor download)
```

**Design principles**

- **Template as data.** The starter app is a typed, placeholdered structure assembled from the user's
  `FeatureSelection` — type-checked, deterministic, and unit-tested (every placeholder substituted, the
  DSL and dependency list match the selection, `migrations` requires `persistence`, `run.sh` is
  executable).
- **Pure core, thin shell.** Generation, substitution, zipping and Base64 are all `commonMain` and
  tested on the JVM. The browser layer is a single anchor-click in `Download.kt`.
- **Live preview.** The form validates project coordinates as you type and shows the files that will
  be included in the ZIP.
- **Standalone build.** Not in the root `settings.gradle.kts`, so a plain `./gradlew build` of the
  library never resolves the Compose/Wasm toolchain.

## Build & run locally

```bash
# From the repository root:
./gradlew -p web/initializr jvmTest                     # fast unit tests of the generator
./gradlew -p web/initializr wasmJsBrowserDistribution   # build the static site
./gradlew -p web/initializr wasmJsBrowserDevelopmentRun # serve with hot reload at http://localhost:8080
```

The production distribution lands in `web/initializr/build/dist/wasmJs/productionExecutable/`.

## Deploy

Deployment is handled by [`.github/workflows/docs.yml`](../../.github/workflows/docs.yml): it builds the
MkDocs site **and** this Wasm distribution and publishes them together to GitHub Pages — docs at the
root, the initializr under `/new/`. The generated projects are pinned to the released Katalyst version
(`-PkatalystVersion`, derived from the release tag), so cutting any release republishes the generator
pinned to that version automatically.

## Notes & trade-offs

- **The generated project depends on published artifacts** (`io.github.darkryh.katalyst:*`), so it
  compiles once the matching release is on Maven Central.
- **Bundle size.** Compose Multiplatform renders via Skia, so the site ships an ~8 MB `skiko.wasm`
  (cached after first load).
- **No Gradle wrapper jar** is shipped in the generated project (binary blobs don't belong in a text
  template); its README / `run.sh` instruct a one-time `gradle wrapper --gradle-version <v>`.
