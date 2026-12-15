package io.github.darkryh.katalyst.initializr

import io.github.darkryh.katalyst.initializr.generate.ProjectGenerator
import io.github.darkryh.katalyst.initializr.model.Engine
import io.github.darkryh.katalyst.initializr.model.Feature
import io.github.darkryh.katalyst.initializr.model.FeatureSelection
import io.github.darkryh.katalyst.initializr.model.ProjectConfig
import io.github.darkryh.katalyst.initializr.model.ProjectConfigValidator
import io.github.darkryh.katalyst.initializr.template.StarterTemplate
import io.github.darkryh.katalyst.initializr.template.TemplateFile
import io.github.darkryh.katalyst.initializr.zip.Base64
import io.github.darkryh.katalyst.initializr.zip.Crc32
import io.github.darkryh.katalyst.initializr.zip.ZipArchive
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GenerationTest {
    private val base =
        ProjectConfig(
            projectName = "Acme Service",
            groupId = "com.acme",
            artifactId = "acme-service",
            packageName = "com.acme.service",
            appVersion = "0.2.0",
            selection = FeatureSelection.FULL,
        )

    private val appPath = "src/main/kotlin/com/acme/service/Application.kt"

    private fun gen(config: ProjectConfig) = ProjectGenerator.generate(config)

    private fun content(config: ProjectConfig, path: String): String =
        gen(config).single { it.path == path }.content

    private fun paths(config: ProjectConfig) = gen(config).map { it.path }

    private fun with(vararg features: Feature, engine: Engine = Engine.NETTY) =
        base.copy(selection = FeatureSelection(engine = engine, features = features.toSet()))

    @Test
    fun defaultConfigIsValid() {
        assertTrue(ProjectConfigValidator.isValid(ProjectConfig.DEFAULT))
    }

    @Test
    fun substitutesEveryPlaceholderForEverySelection() {
        val selections =
            listOf(FeatureSelection.FULL, FeatureSelection.MINIMAL, FeatureSelection.STANDARD)
        for (sel in selections) {
            for (file in gen(base.copy(selection = sel))) {
                assertFalse(file.path.contains("{{"), "unsubstituted token in path: ${file.path}")
                assertFalse(file.content.contains("{{"), "unsubstituted token in ${file.path}")
            }
        }
    }

    @Test
    fun placesSourcesUnderPackagePath() {
        val p = paths(base)
        assertTrue(appPath in p, "Application.kt not at package path: $p")
        assertTrue("src/main/kotlin/com/acme/service/routes/HealthCheckRoutes.kt" in p)
    }

    @Test
    fun buildFileTracksSelectedStarters() {
        val full = content(base, "build.gradle.kts")
        assertContains(full, "io.github.darkryh.katalyst")
        assertTrue(full.contains("katalyst-starter-web"))
        assertTrue(full.contains("katalyst-starter-engine-netty"))
        assertTrue(full.contains("katalyst-starter-persistence"))
        assertTrue(full.contains("katalyst-starter-scheduler"))
        assertTrue(full.contains("katalyst-starter-observability"))
        assertTrue(full.contains("katalyst-starter-test"))

        val minimal = content(base.copy(selection = FeatureSelection.MINIMAL), "build.gradle.kts")
        assertTrue(minimal.contains("katalyst-starter-web"))
        assertTrue(minimal.contains("katalyst-starter-engine-netty"))
        assertFalse(minimal.contains("katalyst-starter-core"), "web brings core transitively")
        assertFalse(minimal.contains("katalyst-starter-persistence"))
        assertFalse(minimal.contains("katalyst-starter-scheduler"))
        assertFalse(minimal.contains("katalyst-starter-observability"))
    }

    @Test
    fun engineSelectionDrivesStarterAndBootstrap() {
        val jetty = with(engine = Engine.JETTY)
        assertTrue(content(jetty, "build.gradle.kts").contains("katalyst-starter-engine-jetty"))
        assertFalse(content(jetty, "build.gradle.kts").contains("katalyst-starter-engine-netty"))
        val app = content(jetty, appPath)
        assertTrue(app.contains("engine(JettyServer)"))
        assertTrue(app.contains("import io.github.darkryh.katalyst.ktor.engine.jetty.JettyServer"))
    }

    @Test
    fun applicationDslMatchesFeatures() {
        val app = content(base, appPath)
        assertTrue(app.contains("enableScheduler()"))
        assertTrue(app.contains("enableWebSockets {"))
        assertTrue(app.contains("feature(MigrationFeature(MigrationOptions("))
        assertTrue(app.contains("database { fromConfiguration() }"))
        assertTrue(app.contains("schema { none() }"))
        assertContains(content(with(Feature.PERSISTENCE), appPath), "schema { createMissing() }")
        assertTrue(app.contains("scanPackages(\"com.acme.service\")"))

        val minimal = content(base.copy(selection = FeatureSelection.MINIMAL), appPath)
        assertTrue(minimal.contains("enableYamlConfiguration()"))
        assertFalse(minimal.contains("enableScheduler()"))
        assertFalse(minimal.contains("MigrationFeature"))
        assertFalse(minimal.contains("database {"))
        assertFalse(minimal.contains("schema {"))
    }

    @Test
    fun persistenceDemonstratorGatedOnPersistence() {
        val p = paths(base)
        assertTrue(p.any { it.endsWith("infra/database/tables/NotesTable.kt") })
        assertTrue(p.any { it.endsWith("infra/database/repositories/NoteRepository.kt") })
        assertTrue(p.any { it.endsWith("routes/NoteRoutes.kt") })

        val minimal = paths(base.copy(selection = FeatureSelection.MINIMAL))
        assertFalse(minimal.any { it.contains("NotesTable") })
        assertFalse(minimal.any { it.contains("NoteRoutes") })
    }

    @Test
    fun migrationsRequirePersistence() {
        // migrations selected but persistence NOT -> effectively off in files, deps and DSL.
        val cfg = with(Feature.MIGRATIONS)
        assertFalse(paths(cfg).any { it.contains("V1CreateNotes") })
        assertFalse(content(cfg, "build.gradle.kts").contains("katalyst-starter-migrations"))
        assertFalse(content(cfg, appPath).contains("MigrationFeature"))

        // with persistence, migrations come through.
        val ok = with(Feature.PERSISTENCE, Feature.MIGRATIONS)
        assertTrue(paths(ok).any { it.endsWith("migrations/V1CreateNotes.kt") })
        assertTrue(content(ok, appPath).contains("MigrationFeature"))
    }

    @Test
    fun runShIsGatedOnObservabilityAndExecutable() {
        val runSh = gen(base).single { it.path == "run.sh" }
        assertTrue(runSh.executable, "run.sh should be marked executable")
        assertTrue(runSh.content.startsWith("#!/usr/bin/env bash"), "run.sh missing shebang")
        assertTrue(runSh.content.contains("installDist"), "run.sh should build via installDist")
        assertTrue(runSh.content.contains("APP_NAME=\"acme-service\""), "run.sh should bind APP_NAME")
        assertTrue(runSh.content.contains("KATALYST_TUI_ENABLED=false"), "run.sh should document the opt-out")
        // {{D}} restored to a literal '$'
        assertTrue(runSh.content.contains("\$SCRIPT_DIR"), "run.sh should carry real bash \$ variables")
        assertFalse(runSh.content.contains("{{"), "run.sh has unsubstituted tokens")

        // no observability -> no run.sh at all.
        val noObs = with(Feature.PERSISTENCE, Feature.SCHEDULER, Feature.WEBSOCKETS)
        assertFalse(paths(noObs).contains("run.sh"))
    }

    @Test
    fun yamlAndLogbackCarryLiteralDollar() {
        val yaml = content(base, "src/main/resources/application.yaml")
        assertTrue(yaml.contains("\${SERVER_PORT:8080}"))
        assertTrue(yaml.contains("database:"))
        val logback = content(base, "src/main/resources/logback.xml")
        assertTrue(logback.contains("\${ROOT_LOG_LEVEL"))

        val minimalYaml =
            content(base.copy(selection = FeatureSelection.MINIMAL), "src/main/resources/application.yaml")
        assertFalse(minimalYaml.contains("database:"))
    }

    @Test
    fun settingsUsesArtifactId() {
        assertTrue(content(base, "settings.gradle.kts").contains("rootProject.name = \"acme-service\""))
    }

    @Test
    fun pinsTheKatalystPluginBomAndToolchain() {
        val build = content(base, "build.gradle.kts")
        assertContains(build, "id(\"io.github.darkryh.katalyst\") version \"${StarterTemplate.KATALYST_VERSION}\"")
        val legacy = StarterTemplate.KATALYST_VERSION.let { it.startsWith("1.0.0-beta") || it.startsWith("1.0.0-alpha") }
        assertEquals(legacy, "katalyst-bom:" in build)
        assertContains(build, "application { mainClass = \"com.acme.service.ApplicationKt\" }")
        assertContains(build, "aotCache {")
        assertContains(build, "enabled.set(true)")
        assertFalse("id(\"io.ktor.plugin\")" in build)
        assertFalse("kotlin(\"jvm\")" in build)
        val settings = content(base, "settings.gradle.kts")
        assertContains(settings, "dependencyResolutionManagement {")
        assertContains(settings, "mavenCentral()")
        assertContains(settings, "google()")
        assertFalse("mavenLocal()" in settings)
        assertContains(
            content(base, "gradle/wrapper/gradle-wrapper.properties"),
            "distributionUrl=https\\://services.gradle.org/distributions/gradle-9.9.4-bin.zip",
        )
        assertContains(content(base, "README.md"), "Use JDK 25. The Katalyst plugin supplies Kotlin 2.5.0")
        assertContains(content(base, "README.md"), "compact object headers")
    }

    @Test
    fun profilesUseCurrentKeysAndEnvironmentOverrides() {
        val resources = "src/main/resources"
        fun yaml(name: String) = content(base, "$resources/$name")
        assertEquals(
            setOf(
                "ktor.deployment.connectionGroupSize",
                "ktor.deployment.workerGroupSize",
                "ktor.deployment.callGroupSize",
            ),
            yamlKeys(yaml("application-dev.yaml")),
        )
        listOf("application-staging.yaml", "application-prod.yaml").forEach { name ->
            assertEquals(
                setOf(
                    "ktor.deployment.host",
                    "ktor.deployment.shutdownGracePeriod",
                    "ktor.deployment.shutdownTimeout",
                    "database.url", "database.driver", "database.username", "database.password",
                    "database.pool.maxSize", "database.pool.minIdle",
                ),
                yamlKeys(yaml(name)),
            )
            assertContains(yaml(name), "url: \${DB_URL}")
        }
        val readme = content(base, "README.md")
        listOf(
            "katalyst.tui.enabled", "katalyst.telemetry.enabled", "katalyst.telemetry.host",
            "katalyst.telemetry.port", "katalyst.telemetry.quiet", "katalyst.telemetry.spill",
            "katalyst.telemetry.memoryBudgetBytes", "katalyst.telemetry.shutdownControl",
        ).forEach { assertContains(readme, "`$it`") }
        assertFalse("katalyst.telemetry.enabled:" in yaml("application.yaml"))
    }

    @Test
    fun everyAdvancedSelectionProducesConsistentDependenciesConfigAndSources() {
        val starters = Regex("""implementation\("io\.github\.darkryh\.katalyst:(katalyst-starter-[\w-]+)"\)""")
        val deploymentKeys = setOf(
            "host", "port", "shutdownGracePeriod", "shutdownTimeout", "connectionGroupSize", "workerGroupSize",
            "callGroupSize", "maxInitialLineLength", "maxHeaderSize", "maxChunkSize", "connectionIdleTimeoutMs",
        ).map { "ktor.deployment.$it" }
        val featureKeys = mapOf(
            Feature.PERSISTENCE to setOf(
                "database.url", "database.driver", "database.username", "database.password", "database.pool.maxSize",
                "database.pool.minIdle", "database.pool.connectionTimeout", "database.pool.idleTimeout",
                "database.pool.maxLifetime", "database.pool.poolName", "database.pool.keepaliveTime",
                "database.pool.leakDetectionThreshold", "transaction.logging.enabled",
            ),
            Feature.MIGRATIONS to setOf("starter.migrations.schema-table"),
            Feature.SCHEDULER to setOf("starter.heartbeat.interval-seconds"),
            Feature.WEBSOCKETS to setOf("starter.websockets.timeout-seconds", "starter.websockets.max-frame-bytes"),
            Feature.OBSERVABILITY to setOf("ktor.application.id"),
        )
        val featureFiles = mapOf(
            Feature.PERSISTENCE to "NoteRoutes.kt",
            Feature.MIGRATIONS to "V1CreateNotes.kt",
            Feature.SCHEDULER to "HeartbeatTask.kt",
            Feature.WEBSOCKETS to "NotificationSocketRoutes.kt",
            Feature.OBSERVABILITY to "run.sh",
        )

        for (engine in Engine.entries) {
            for (mask in 0 until (1 shl Feature.entries.size)) {
                val selected = Feature.entries.filter { (mask and (1 shl it.ordinal)) != 0 }.toSet()
                val active = when {
                    Feature.PERSISTENCE !in selected -> selected - Feature.MIGRATIONS
                    else -> selected
                }
                val fixture = "$engine / $selected"
                val generated = gen(base.copy(selection = FeatureSelection(engine, selected)))
                val files = generated.associate { it.path to it.content }
                assertEquals(generated.size, files.size, fixture)
                assertTrue(generated.none { "{{" in it.path || "{{" in it.content }, fixture)

                val expectedStarters =
                    setOf("katalyst-starter-web", "katalyst-starter-engine-${engine.id}") + active.map { it.starter }
                val actualStarters = starters.findAll(files.getValue("build.gradle.kts")).map { it.groupValues[1] }.toList()
                assertEquals(expectedStarters, actualStarters.toSet(), fixture)
                assertEquals(expectedStarters.size, actualStarters.size, fixture)
                assertContains(files.getValue(appPath), "engine(${engine.serverObject})", message = fixture)
                assertTrue(files.keys.any { it.endsWith("/StarterRoutesTest.kt") }, fixture)
                featureFiles.forEach { (feature, name) ->
                    assertEquals(feature in active, files.keys.any { it.substringAfterLast('/') == name }, fixture)
                }
                val engineKeys = if (engine == Engine.JETTY) setOf("ktor.deployment.minThreads", "ktor.deployment.maxThreads") else emptySet()
                val expectedKeys = (deploymentKeys + engineKeys + active.flatMap(featureKeys::getValue)).toSet()
                assertEquals(expectedKeys, yamlKeys(files.getValue("src/main/resources/application.yaml")), fixture)
            }
        }
    }

    // The starter only emits mappings and scalar values. Track their leaf paths independently of the template.
    private fun yamlKeys(yaml: String): Set<String> {
        val parents = mutableListOf<Pair<Int, String>>()
        return buildSet {
            for (line in yaml.lineSequence()) {
                val field = line.trimStart()
                if (field.isBlank() || field.startsWith("#")) continue
                val depth = line.length - field.length
                while (parents.lastOrNull()?.first?.let { it >= depth } == true) parents.removeAt(parents.lastIndex)
                val key = field.substringBefore(':')
                if (field.substringAfter(':').isBlank()) {
                    parents.add(depth to key)
                } else {
                    val path = (parents.map { it.second } + key).joinToString(".")
                    assertTrue(add(path), "duplicate generated YAML key: $path")
                }
            }
        }
    }

    @Test
    fun noLeftoverDollarMarker() {
        for (file in gen(base)) {
            assertFalse(file.content.contains("{{D}}"), "leftover {{D}} in ${file.path}")
        }
    }

    @Test
    fun zipRecordsUnixExecutableModeForRunSh() {
        val zip = ZipArchive.create(gen(base))
        val cdSig = byteArrayOf(0x50, 0x4B, 0x01, 0x02)
        var seenExecutable = false
        var i = 0
        while (i <= zip.size - 4) {
            if (zip[i] == cdSig[0] && zip[i + 1] == cdSig[1] && zip[i + 2] == cdSig[2] && zip[i + 3] == cdSig[3]) {
                val nameLen = (zip[i + 28].toInt() and 0xFF) or ((zip[i + 29].toInt() and 0xFF) shl 8)
                val mode = (zip[i + 40].toInt() and 0xFF) or ((zip[i + 41].toInt() and 0xFF) shl 8)
                val name = zip.copyOfRange(i + 46, i + 46 + nameLen).decodeToString()
                if (name == "run.sh") {
                    assertEquals(0x81ED, mode, "run.sh should be mode 0o100755")
                    seenExecutable = true
                } else {
                    assertEquals(0x81A4, mode, "$name should be mode 0o100644")
                }
            }
            i++
        }
        assertTrue(seenExecutable, "run.sh entry not found in central directory")
    }

    @Test
    fun zipHasValidSignatureAndEntryCount() {
        val files = gen(base)
        val zip = ZipArchive.create(files)
        assertEquals(0x50, zip[0].toInt() and 0xFF)
        assertEquals(0x4B, zip[1].toInt() and 0xFF)
        assertEquals(0x03, zip[2].toInt() and 0xFF)
        assertEquals(0x04, zip[3].toInt() and 0xFF)

        val eocdSig = byteArrayOf(0x50, 0x4B, 0x05, 0x06)
        val eocd = lastIndexOf(zip, eocdSig)
        assertTrue(eocd >= 0, "no EOCD record found")
        val totalEntries = (zip[eocd + 10].toInt() and 0xFF) or ((zip[eocd + 11].toInt() and 0xFF) shl 8)
        assertEquals(files.size, totalEntries)
    }

    @Test
    fun crc32MatchesKnownVector() {
        assertEquals(0xCBF43926L, Crc32.compute("123456789".encodeToByteArray()))
    }

    @Test
    fun base64MatchesKnownVectors() {
        assertEquals("TWFu", Base64.encode("Man".encodeToByteArray()))
        assertEquals("TWE=", Base64.encode("Ma".encodeToByteArray()))
        assertEquals("TQ==", Base64.encode("M".encodeToByteArray()))
    }

    @Test
    fun zipNameFromArtifact() {
        assertEquals("acme-service.zip", ProjectGenerator.zipName(base))
    }

    private fun lastIndexOf(haystack: ByteArray, needle: ByteArray): Int {
        outer@ for (i in haystack.size - needle.size downTo 0) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    // A tiny guard that the demonstrator files never accidentally embed a raw triple-quote (which
    // would not survive being authored inside StarterTemplate's own Kotlin strings).
    @Test
    fun noTripleQuoteInGeneratedKotlin() {
        for (file: TemplateFile in gen(base)) {
            if (file.path.endsWith(".kt")) {
                assertFalse(file.content.contains("\"\"\""), "triple-quote leaked into ${file.path}")
            }
        }
    }
}
