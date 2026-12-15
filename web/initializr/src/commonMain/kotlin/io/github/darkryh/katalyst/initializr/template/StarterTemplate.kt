package io.github.darkryh.katalyst.initializr.template

import io.github.darkryh.katalyst.initializr.model.Engine
import io.github.darkryh.katalyst.initializr.model.Feature
import io.github.darkryh.katalyst.initializr.model.FeatureSelection
import io.github.darkryh.katalyst.initializr.model.ProjectConfig

/**
 * The "minimal runnable app" starter template: a complete, idiomatic Katalyst project expressed as
 * placeholdered files, *assembled from the user's [FeatureSelection]*. Unlike a static template, the
 * dependency list, the `Application.kt` DSL body, `application.yaml`, the README and the set of
 * demonstrator files all vary with which starters are selected — so the download only ever contains
 * (and only ever references) the features the user actually chose.
 *
 * The generator ([io.github.darkryh.katalyst.initializr.generate.ProjectGenerator]) then substitutes
 * the remaining `{{...}}` identity tokens (`{{PACKAGE}}`, `{{GROUP_ID}}`, …). This file owns *feature
 * composition*; the generator owns *identity substitution*.
 *
 * ### Tokens left for the generator
 * `{{PROJECT_NAME}}` `{{GROUP_ID}}` `{{ARTIFACT_ID}}` `{{PACKAGE}}` `{{PACKAGE_PATH}}`
 * `{{APP_VERSION}}` `{{KATALYST_VERSION}}` `{{KOTLIN_VERSION}}` `{{KTOR_VERSION}}` `{{GRADLE_VERSION}}` `{{JVM}}`
 * and `{{D}}` — a literal `$` (so bash/YAML `${...}` and Kotlin templates stay readable here).
 */
object StarterTemplate {
    /** The Katalyst artifact version the generated project depends on — injected at build time. */
    val KATALYST_VERSION: String = BuildInfo.KATALYST_VERSION

    /** Kotlin version for the generated project — kept in lockstep with the library's own. */
    const val KOTLIN_VERSION: String = "2.5.0"

    /** Ktor version shown in the toolchain preview — kept in lockstep with the library's own. */
    const val KTOR_VERSION: String = "3.6.2"

    /** Gradle version the generated wrapper targets (used in the run.sh bootstrap hint). */
    const val GRADLE_VERSION: String = "9.9.4"

    /** JVM toolchain the generated project compiles against. */
    const val JVM_TARGET: String = "25"

    private const val PKG = "src/main/kotlin/{{PACKAGE_PATH}}"

    /** The raw, placeholdered files for [config]. Paths are repository-relative. */
    fun files(config: ProjectConfig): List<TemplateFile> {
        val sel = config.selection
        return buildList {
            add(TemplateFile("settings.gradle.kts", SETTINGS_GRADLE))
            add(TemplateFile("gradle.properties", GRADLE_PROPERTIES))
            add(TemplateFile("gradle/wrapper/gradle-wrapper.properties", WRAPPER_PROPERTIES))
            add(TemplateFile("build.gradle.kts", buildGradle(sel)))
            add(TemplateFile(".gitignore", GITIGNORE))
            add(TemplateFile("README.md", readme(sel)))
            add(TemplateFile("src/main/resources/application.yaml", StarterConfiguration.base(sel)))
            add(TemplateFile("src/main/resources/application-dev.yaml", StarterConfiguration.dev))
            add(TemplateFile("src/main/resources/application-staging.yaml", StarterConfiguration.staging(sel)))
            add(TemplateFile("src/main/resources/application-prod.yaml", StarterConfiguration.prod(sel)))
            add(TemplateFile("src/main/resources/logback.xml", LOGBACK_XML))
            add(TemplateFile("$PKG/Application.kt", applicationKt(sel)))
            add(TemplateFile("$PKG/config/HttpConfig.kt", HTTP_CONFIG))
            add(TemplateFile("$PKG/routes/HealthCheckRoutes.kt", HEALTH_ROUTES))
            add(TemplateFile("src/test/kotlin/{{PACKAGE_PATH}}/StarterRoutesTest.kt", starterRoutesTest(sel)))

            if (sel.isEnabled(Feature.PERSISTENCE)) {
                add(TemplateFile("$PKG/domain/Note.kt", NOTE))
                add(TemplateFile("$PKG/infra/database/entities/NoteEntity.kt", NOTE_ENTITY))
                add(TemplateFile("$PKG/infra/database/tables/NotesTable.kt", NOTES_TABLE))
                add(TemplateFile("$PKG/infra/database/repositories/NoteRepository.kt", NOTE_REPOSITORY))
                add(TemplateFile("$PKG/routes/NoteRoutes.kt", NOTE_ROUTES))
            }
            if (sel.isEnabled(Feature.MIGRATIONS)) {
                add(TemplateFile("$PKG/migrations/V1CreateNotes.kt", V1_CREATE_NOTES))
            }
            if (sel.isEnabled(Feature.SCHEDULER)) {
                add(TemplateFile("$PKG/scheduler/HeartbeatTask.kt", HEARTBEAT_TASK))
            }
            if (sel.isEnabled(Feature.WEBSOCKETS)) {
                add(TemplateFile("$PKG/routes/NotificationSocketRoutes.kt", NOTIFICATION_SOCKET))
            }
            // The run.sh debug launcher exists to attach the embedded TUI inspector to a real
            // terminal — so it ships only when the observability starter is selected.
            if (sel.isEnabled(Feature.OBSERVABILITY)) {
                add(TemplateFile("run.sh", RUN_SH, executable = true))
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Assembled (feature-dependent) files
    // ---------------------------------------------------------------------------------------------

    private fun dep(artifact: String) = "    implementation(\"io.github.darkryh.katalyst:$artifact\")"

    // These assembled files vary line-by-line with the selection, so they are built as explicit line
    // lists (never a trimIndent block with an interpolated multi-line piece — that would key trimIndent
    // off the interpolated content's indentation and corrupt the output).
    private fun buildGradle(sel: FeatureSelection): String =
        buildList {
            add("plugins {")
            add("    // Applies Kotlin JVM, serialization and application, and links the boot and test plans.")
            add("    id(\"io.github.darkryh.katalyst\") version \"{{KATALYST_VERSION}}\"")
            add("}")
            add("")
            add("group = \"{{GROUP_ID}}\"")
            add("version = \"{{APP_VERSION}}\"")
            add("")
            add("application { mainClass = \"{{PACKAGE}}.ApplicationKt\" }")
            add("")
            add("// The linker infers scanPackages from Application.kt. The plugin sets the Java {{JVM}} toolchain.")
            add("// Installed launchers enable compact object headers and native access by default.")
            add("katalyst {")
            add("    aotCache {")
            add("        // Adds the optional HotSpot cache launcher support. Training is a separate task.")
            add("        enabled.set(true)")
            add("    }")
            add("}")
            add("")
            add("dependencies {")
            // Older published plugins need an explicit platform when Pages targets a prior tag.
            if (KATALYST_VERSION.startsWith("1.0.0-beta") || KATALYST_VERSION.startsWith("1.0.0-alpha")) {
                add("    implementation(platform(\"io.github.darkryh.katalyst:katalyst-bom:{{KATALYST_VERSION}}\"))")
            }
            add(dep("katalyst-starter-web"))
            add(dep(sel.engine.starter))
            sel.enabled.forEach { add(dep(it.starter)) }
            add("    testImplementation(\"io.github.darkryh.katalyst:katalyst-starter-test\")")
            add("}")
            add("")
            add("tasks.test {")
            add("    useJUnitPlatform()")
            add("}")
        }.joinToString("\n") + "\n"

    private fun applicationKt(sel: FeatureSelection): String {
        val migrations = sel.isEnabled(Feature.MIGRATIONS)
        val sockets = sel.isEnabled(Feature.WEBSOCKETS)
        val imports =
            buildList {
                add("io.github.darkryh.katalyst.config.yaml.enableYamlConfiguration")
                if (migrations || sockets) add("io.github.darkryh.katalyst.config.yaml.YamlConfigurationSource")
                add("io.github.darkryh.katalyst.di.feature.enableServerTuning")
                add("io.github.darkryh.katalyst.di.feature.enableEvents")
                add("io.github.darkryh.katalyst.di.katalystApplication")
                add("io.github.darkryh.katalyst.koin.KoinBeanEngine")
                add(sel.engine.importFqn)
                if (migrations) {
                    add("io.github.darkryh.katalyst.config.provider.requiredString")
                    add("io.github.darkryh.katalyst.migrations.feature.MigrationFeature")
                    add("io.github.darkryh.katalyst.migrations.options.MigrationOptions")
                }
                if (sel.isEnabled(Feature.SCHEDULER)) add("io.github.darkryh.katalyst.scheduler.enableScheduler")
                if (sockets) {
                    add("io.github.darkryh.katalyst.config.provider.requiredLong")
                    add("io.github.darkryh.katalyst.websockets.enableWebSockets")
                    add("kotlin.time.Duration.Companion.seconds")
                }
            }.sorted()

        return buildList {
            add("package {{PACKAGE}}")
            add("")
            imports.forEach { add("import $it") }
            add("")
            add("/**")
            add(" * Boots with the plan linked by Gradle from the components under `{{PACKAGE}}`.")
            add(" * Set KATALYST_PROFILE to dev, staging or prod to overlay application.yaml.")
            add(" */")
            add("fun main(args: Array<String>) = katalystApplication(args) {")
            add("    engine(${sel.engine.serverObject})")
            add("    beanEngine(KoinBeanEngine)")
            add("")
            if (migrations || sockets) {
                add("    val source = YamlConfigurationSource()")
                add("")
            }
            add("    features {")
            // enableYamlConfiguration() installs the config source synchronously here, so it must
            // precede database { fromConfiguration() } (which reads database.* from it).
            add(if (migrations || sockets) "        enableYamlConfiguration(source)" else "        enableYamlConfiguration()")
            add("        enableServerTuning()")
            add("        enableEvents()")
            if (migrations) {
                add("        feature(MigrationFeature(MigrationOptions(")
                add("            schemaTable = source.requiredString(\"starter.migrations.schema-table\"),")
                add("        )))")
            }
            if (sel.isEnabled(Feature.SCHEDULER)) add("        enableScheduler()")
            if (sockets) {
                add("        enableWebSockets {")
                add("            timeout = source.requiredLong(\"starter.websockets.timeout-seconds\").seconds")
                add("            maxFrameSize = source.requiredLong(\"starter.websockets.max-frame-bytes\")")
                add("        }")
            }
            add("    }")
            if (sel.isEnabled(Feature.PERSISTENCE)) {
                add("")
                add("    database { fromConfiguration() }")
            }
            add("")
            add("    scanPackages(\"{{PACKAGE}}\")")
            if (sel.isEnabled(Feature.PERSISTENCE)) {
                add(if (migrations) "    schema { none() } // Migrations manage the schema." else "    schema { createMissing() }")
            }
            add("}")
        }.joinToString("\n") + "\n"
    }

    private fun starterRoutesTest(sel: FeatureSelection): String = buildList {
        add("package {{PACKAGE}}")
        add("")
        if (sel.isEnabled(Feature.MIGRATIONS)) {
            add("import io.github.darkryh.katalyst.di.config.SchemaPolicy")
            add("import io.github.darkryh.katalyst.migrations.feature.MigrationFeature")
            add("import io.github.darkryh.katalyst.migrations.options.MigrationOptions")
        }
        add("import io.github.darkryh.katalyst.testing.ktor.katalystTestApplication")
        add("import io.ktor.client.request.get")
        if (sel.isEnabled(Feature.PERSISTENCE)) {
            add("import io.ktor.client.request.post")
            add("import io.ktor.client.request.setBody")
        }
        add("import io.ktor.client.statement.bodyAsText")
        if (sel.isEnabled(Feature.PERSISTENCE)) add("import io.ktor.http.ContentType")
        add("import io.ktor.http.HttpStatusCode")
        if (sel.isEnabled(Feature.PERSISTENCE)) add("import io.ktor.http.contentType")
        add("import io.ktor.server.testing.ApplicationTestBuilder")
        add("import kotlin.test.Test")
        add("import kotlin.test.assertEquals")
        if (sel.isEnabled(Feature.PERSISTENCE)) add("import kotlin.test.assertContains")
        add("")
        add("class StarterRoutesTest {")
        add("    @Test")
        add("    fun healthRouteIsLinked() = withStarter {")
        add("        val response = client.get(\"/health\")")
        add("        assertEquals(HttpStatusCode.OK, response.status)")
        add("        assertEquals(\"{\\\"status\\\":\\\"UP\\\"}\", response.bodyAsText())")
        add("    }")
        if (sel.isEnabled(Feature.PERSISTENCE)) {
            add("")
            add("    @Test")
            add("    fun savesAndListsNotes() = withStarter {")
            add("        val response = client.post(\"/api/notes\") {")
            add("            contentType(ContentType.Application.Json)")
            add("            setBody(\"{\\\"title\\\":\\\"Hello, Katalyst\\\"}\")")
            add("        }")
            add("        assertEquals(HttpStatusCode.Created, response.status)")
            add("        assertContains(client.get(\"/api/notes\").bodyAsText(), \"Hello, Katalyst\")")
            add("    }")
        }
        add("")
        add("    private fun withStarter(test: suspend ApplicationTestBuilder.() -> Unit) =")
        add("        katalystTestApplication(configureEnvironment = {")
        add("            scan(\"{{PACKAGE}}\")")
        if (sel.isEnabled(Feature.SCHEDULER)) {
            add("            config(\"starter.heartbeat.interval-seconds\", 30L)")
        } else {
            add("            disableScheduler()")
        }
        if (sel.isEnabled(Feature.MIGRATIONS)) {
            add("            schema(SchemaPolicy.NONE)")
            add("            feature(MigrationFeature(MigrationOptions()))")
        }
        add("        }) { test() }")
        add("}")
    }.joinToString("\n") + "\n"

    private fun readme(sel: FeatureSelection): String = buildList {
        add("# {{PROJECT_NAME}}")
        add("")
        add("## Build and run")
        add("")
        add("Use JDK {{JVM}}. The Katalyst plugin supplies Kotlin {{KOTLIN_VERSION}}, the Java toolchain")
        add("and the build-time AOT linker. Katalyst boots from the packaged application plan.")
        add("Gradle links a separate plan for the test classpath.")
        add("")
        add("Bootstrap the wrapper once with a local Gradle installation. The ZIP includes its")
        add("distribution pin. Gradle generates the executable scripts and wrapper JAR.")
        add("")
        add("```bash")
        add("gradle wrapper --gradle-version {{GRADLE_VERSION}}")
        add("./gradlew build")
        if (sel.isEnabled(Feature.OBSERVABILITY)) {
            add("./run.sh")
        } else {
            add("./gradlew installDist")
            add("./build/install/{{ARTIFACT_ID}}/bin/{{ARTIFACT_ID}}")
        }
        add("```")
        add("")
        add("Use `./gradlew run` for an IDE Gradle run configuration. The installed launcher enables")
        add("compact object headers and native access on JDK {{JVM}}.")
        add("")
        add("To train the optional HotSpot cache, run `./gradlew trainKatalystAotCache` with an isolated")
        add("configuration and a free server port. For persistence, use a disposable training database.")
        add("The installed launcher loads `aot-cache/app.aot` when present.")
        add("")
        add("## Configuration")
        add("")
        add("Set `KATALYST_PROFILE` to `dev`, `staging` or `prod` to overlay `application.yaml` with")
        add("`application-<profile>.yaml`. Values such as `{{D}}{SERVER_PORT:8080}` can be overridden")
        add("through the environment. The base profile listens on `127.0.0.1:8080`.")
        if (sel.isEnabled(Feature.PERSISTENCE)) {
            add("")
            add("The base and dev profiles use an in-memory H2 database. The data resets on restart.")
            add("Set `DB_URL`, `DB_USERNAME`, and `DB_PASSWORD` for staging and production. They")
            add("default to the PostgreSQL driver. To change drivers, set `DB_DRIVER`.")
        }
        if (sel.isEnabled(Feature.OBSERVABILITY)) {
            add("")
            add("## Inspector")
            add("")
            add("Run `./run.sh` in a terminal to open the embedded inspector. `/exit` closes the inspector")
            add("and leaves the service running. `/shutdown` or two Ctrl+C presses stop the service.")
            add("Headless launches use plain logs. Use `./run.sh --attach` to connect from another")
            add("terminal or `./run.sh --doctor` to check discovery and attach without a terminal.")
            add("")
            add("| Environment variable | JVM property | Default |")
            add("| --- | --- | --- |")
            add("| `KATALYST_TUI_ENABLED` | `katalyst.tui.enabled` | `true` |")
            add("| `KATALYST_TELEMETRY_ENABLED` | `katalyst.telemetry.enabled` | `true` |")
            add("| `KATALYST_TELEMETRY_HOST` | `katalyst.telemetry.host` | `127.0.0.1` (loopback only) |")
            add("| `KATALYST_TELEMETRY_PORT` | `katalyst.telemetry.port` | `0` (OS-assigned) |")
            add("| `KATALYST_TELEMETRY_MEMORY_BUDGET_BYTES` | `katalyst.telemetry.memoryBudgetBytes` | `12582912` |")
            add("| `KATALYST_TELEMETRY_SPILL` | `katalyst.telemetry.spill` | `false` |")
            add("| `KATALYST_TELEMETRY_QUIET` | `katalyst.telemetry.quiet` | `false` |")
            add("| `KATALYST_TELEMETRY_SHUTDOWN_CONTROL` | `katalyst.telemetry.shutdownControl` | `true` |")
            add("")
            add("JVM properties take precedence over environment variables. The launcher's `JAVA_OPTS`")
            add("accepts `-D` flags. Descriptors are stored in `~/.katalyst/run` by default or")
            add("`{{D}}XDG_STATE_HOME/katalyst/run` when `XDG_STATE_HOME` is set.")
        }
        add("")
        add("## Endpoints")
        add("")
        add("- `GET /health` returns the service status.")
        if (sel.isEnabled(Feature.PERSISTENCE)) {
            add("- `GET /api/notes` lists notes. `POST /api/notes` accepts a JSON body with a `title`.")
        }
        if (sel.isEnabled(Feature.WEBSOCKETS)) {
            add("- `WS /ws/notifications` sends a welcome message and answers `ping` with `pong`.")
        }
        if (sel.isEnabled(Feature.SCHEDULER)) {
            add("")
            add("The sample heartbeat logs at the interval set by `HEARTBEAT_INTERVAL_SECONDS`.")
        }
    }.joinToString("\n") + "\n"

    // ---------------------------------------------------------------------------------------------
    // Static files
    // ---------------------------------------------------------------------------------------------

    private val SETTINGS_GRADLE =
        """
        pluginManagement {
            repositories {
                mavenCentral()
                gradlePluginPortal()
            }
        }

        dependencyResolutionManagement {
            repositories {
                mavenCentral()
                // The observability starter uses AndroidX artifacts through Compose.
                google()
            }
        }

        rootProject.name = "{{ARTIFACT_ID}}"
        """.trimIndent() + "\n"

    private val WRAPPER_PROPERTIES =
        """
        distributionBase=GRADLE_USER_HOME
        distributionPath=wrapper/dists
        distributionSha256Sum=b2e9488498a2495d12f499d55c9a16fc48b1961ef051d384e13276e333de9f9b
        distributionUrl=https\://services.gradle.org/distributions/gradle-{{GRADLE_VERSION}}-bin.zip
        networkTimeout=10000
        validateDistributionUrl=true
        zipStoreBase=GRADLE_USER_HOME
        zipStorePath=wrapper/dists
        """.trimIndent() + "\n"

    private val GRADLE_PROPERTIES =
        """
        kotlin.code.style=official
        org.gradle.jvmargs=-Xmx1g -Dfile.encoding=UTF-8
        org.gradle.caching=true
        """.trimIndent() + "\n"

    private val GITIGNORE =
        """
        .gradle/
        build/
        .idea/
        *.iml
        *.log
        .DS_Store
        """.trimIndent() + "\n"

    private val LOGBACK_XML =
        """
        <configuration>
            <property name="ROOT_LOG_LEVEL" value="{{D}}{ROOT_LOG_LEVEL:-INFO}"/>

            <appender name="STDOUT" class="ch.qos.logback.core.ConsoleAppender">
                <encoder class="ch.qos.logback.classic.encoder.PatternLayoutEncoder">
                    <pattern>%d{HH:mm:ss.SSS} [%thread] %-5level %logger{36} - %msg%n</pattern>
                    <charset>UTF-8</charset>
                </encoder>
            </appender>

            <!-- Loggers inherit the root level so the embedded inspector can quiet the console. -->
            <root level="{{D}}{ROOT_LOG_LEVEL}">
                <appender-ref ref="STDOUT"/>
            </root>
        </configuration>
        """.trimIndent() + "\n"

    private val HTTP_CONFIG =
        """
        package {{PACKAGE}}.config

        import io.github.darkryh.katalyst.ktor.middleware.katalystMiddleware
        import io.ktor.serialization.kotlinx.json.json
        import io.ktor.server.application.Application
        import io.ktor.server.application.install
        import io.ktor.server.plugins.contentnegotiation.ContentNegotiation

        /** Configures JSON for the HTTP routes. The linker includes this middleware in the boot plan. */
        fun Application.httpConfig() = katalystMiddleware {
            install(ContentNegotiation) { json() }
        }
        """.trimIndent() + "\n"

    private val HEALTH_ROUTES =
        """
        package {{PACKAGE}}.routes

        import io.github.darkryh.katalyst.ktor.builder.katalystRouting
        import io.ktor.http.HttpStatusCode
        import io.ktor.server.response.respond
        import io.ktor.server.routing.Route
        import io.ktor.server.routing.get
        import kotlinx.serialization.Serializable

        @Serializable
        data class HealthStatus(val status: String)

        /**
         * The linker adds this route to the boot plan from the `katalystRouting { }` call.
         */
        @Suppress("unused")
        fun Route.healthCheckRoutes() = katalystRouting {
            get("/health") {
                call.respond(HttpStatusCode.OK, HealthStatus(status = "UP"))
            }
        }
        """.trimIndent() + "\n"



    // ---- persistence demonstrator (Note) ----

    private val NOTE =
        """
        package {{PACKAGE}}.domain

        import kotlinx.serialization.Serializable

        /** API/domain model for a note. */
        @Serializable
        data class Note(
            val id: Long,
            val title: String,
            val createdAtMillis: Long,
        )
        """.trimIndent() + "\n"

    private val NOTE_ENTITY =
        """
        package {{PACKAGE}}.infra.database.entities

        import io.github.darkryh.katalyst.repositories.Identifiable

        /** Persistence entity — `id` is null until first saved. */
        data class NoteEntity(
            override val id: Long? = null,
            val title: String,
            val createdAtMillis: Long,
        ) : Identifiable<Long>
        """.trimIndent() + "\n"

    private val NOTES_TABLE =
        """
        package {{PACKAGE}}.infra.database.tables

        import {{PACKAGE}}.infra.database.entities.NoteEntity
        import io.github.darkryh.katalyst.core.persistence.Table
        import io.github.darkryh.katalyst.core.persistence.mapping
        import org.jetbrains.exposed.v1.core.dao.id.LongIdTable

        /**
         * Exposed table and the row-to-entity mapping Katalyst repositories use.
         */
        object NotesTable : LongIdTable("notes"), Table<Long, NoteEntity> {
            val title = varchar("title", 200)
            val createdAtMillis = long("created_at_millis")

            override val mapping = mapping<Long, NoteEntity> {
                generatedId(id, NoteEntity::id)
                field(title, NoteEntity::title)
                field(createdAtMillis, NoteEntity::createdAtMillis)

                construct {
                    NoteEntity(
                        id = this[id],
                        title = this[title],
                        createdAtMillis = this[createdAtMillis],
                    )
                }
            }
        }
        """.trimIndent() + "\n"

    private val NOTE_REPOSITORY =
        """
        package {{PACKAGE}}.infra.database.repositories

        import {{PACKAGE}}.infra.database.entities.NoteEntity
        import {{PACKAGE}}.infra.database.tables.NotesTable
        import io.github.darkryh.katalyst.repositories.CrudRepository
        import org.jetbrains.exposed.v1.core.dao.id.LongIdTable

        /**
         * Discovered because it implements `CrudRepository`. You get save / saveAll / findById /
         * findAll / count / delete for free — just point it at the table.
         */
        class NoteRepository : CrudRepository<Long, NoteEntity> {
            override val table: LongIdTable = NotesTable
        }
        """.trimIndent() + "\n"

    private val NOTE_ROUTES =
        """
        package {{PACKAGE}}.routes

        import {{PACKAGE}}.domain.Note
        import {{PACKAGE}}.infra.database.entities.NoteEntity
        import {{PACKAGE}}.infra.database.repositories.NoteRepository
        import io.github.darkryh.katalyst.ktor.builder.katalystRouting
        import io.github.darkryh.katalyst.ktor.extension.ktInject
        import io.github.darkryh.katalyst.transactions.manager.DatabaseTransactionManager
        import io.ktor.http.HttpStatusCode
        import io.ktor.server.request.receive
        import io.ktor.server.response.respond
        import io.ktor.server.routing.Route
        import io.ktor.server.routing.get
        import io.ktor.server.routing.post
        import io.ktor.server.routing.route
        import kotlinx.serialization.Serializable

        @Serializable
        data class CreateNoteRequest(val title: String)

        /**
         * Injects the repository and the transaction manager with `by call.ktInject<T>()`; repository
         * reads/writes run inside `transactionManager.transaction { }`.
         */
        @Suppress("unused")
        fun Route.noteRoutes() = katalystRouting {
            route("/api/notes") {
                get {
                    val repository by call.ktInject<NoteRepository>()
                    val transactionManager by call.ktInject<DatabaseTransactionManager>()
                    val notes = transactionManager.transaction { repository.findAll() }
                    call.respond(notes.map(NoteEntity::toNote))
                }

                post {
                    val repository by call.ktInject<NoteRepository>()
                    val transactionManager by call.ktInject<DatabaseTransactionManager>()
                    val request = call.receive<CreateNoteRequest>()
                    val saved = transactionManager.transaction {
                        repository.save(
                            NoteEntity(title = request.title, createdAtMillis = System.currentTimeMillis()),
                        )
                    }
                    call.respond(HttpStatusCode.Created, saved.toNote())
                }
            }
        }

        private fun NoteEntity.toNote() = Note(
            id = requireNotNull(id) { "persisted note is missing an id" },
            title = title,
            createdAtMillis = createdAtMillis,
        )
        """.trimIndent() + "\n"

    // ---- migrations demonstrator ----

    private val V1_CREATE_NOTES =
        """
        package {{PACKAGE}}.migrations

        import io.github.darkryh.katalyst.migrations.sql.SqlMigration

        /** Owns the notes schema. SqlMigration checksums these statements and the runner records the result. */
        class V1CreateNotes : SqlMigration() {
            override val id: String = "1_create_notes"
            override val description: String = "Create the notes table"

            override fun statements() = listOf(
                "CREATE TABLE notes (" +
                    "id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, " +
                    "title VARCHAR(200) NOT NULL, " +
                    "created_at_millis BIGINT NOT NULL)",
            )
        }
        """.trimIndent() + "\n"

    // ---- scheduler demonstrator ----

    private val HEARTBEAT_TASK =
        """
        package {{PACKAGE}}.scheduler

        import io.github.darkryh.katalyst.config.provider.ConfigPrefix
        import io.github.darkryh.katalyst.core.component.Service
        import io.github.darkryh.katalyst.scheduler.extension.requireScheduler
        import io.github.darkryh.katalyst.scheduler.job.SchedulerJobHandle
        import org.slf4j.LoggerFactory
        import kotlin.time.Duration.Companion.seconds

        @ConfigPrefix("starter.heartbeat")
        data class HeartbeatSettings(val intervalSeconds: Long) {
            init {
                require(intervalSeconds > 0) { "starter.heartbeat.interval-seconds must be positive" }
            }
        }

        /** The scheduler linker includes the job registration from this service's jobs method. */
        class HeartbeatTask(private val settings: HeartbeatSettings) : Service {
            private val log = LoggerFactory.getLogger(HeartbeatTask::class.java)
            private val scheduler = requireScheduler()

            @Suppress("unused")
            fun jobs(): SchedulerJobHandle = scheduler.jobs {
                fixedRate("heartbeat", settings.intervalSeconds.seconds) {
                    log.info("heartbeat {}", System.currentTimeMillis())
                }
            }
        }
        """.trimIndent() + "\n"

    // ---- websockets demonstrator ----

    private val NOTIFICATION_SOCKET =
        """
        package {{PACKAGE}}.routes

        import io.github.darkryh.katalyst.ktor.websocket.katalystWebSockets
        import io.ktor.server.websocket.webSocket
        import io.ktor.server.routing.Route
        import io.ktor.websocket.Frame
        import io.ktor.websocket.readText

        /**
         * A socket route uses the `katalystWebSockets { }` DSL. This one greets on connect and replies
         * `pong` to a `ping`. Requires `enableWebSockets()`.
         */
        @Suppress("unused")
        fun Route.notificationSocketRoutes() = katalystWebSockets {
            webSocket("/ws/notifications") {
                send(Frame.Text("{\"type\":\"welcome\"}"))
                for (frame in incoming) {
                    if (frame is Frame.Text && frame.readText() == "ping") {
                        send(Frame.Text("{\"type\":\"pong\"}"))
                    }
                }
            }
        }
        """.trimIndent() + "\n"

    // ---- run.sh (observability only) ----
    // Bash uses `$`, which is also Kotlin's template marker — so every `$` here is the `{{D}}` token,
    // restored to a literal `$` by the generator.
    private val RUN_SH =
        """
        #!/usr/bin/env bash
        set -euo pipefail

        # Build and run this Katalyst service in the current terminal.
        #
        # Run from a REAL terminal (Terminal.app, iTerm, the IntelliJ Terminal tab, or ssh): once the app
        # is ready, the embedded Katalyst TUI inspector takes over as the default developer view — live
        # telemetry. /exit closes the inspector, while /shutdown or two Ctrl+C presses stop the
        # service. Headless launches use plain logs.
        #
        #   ./run.sh            build and launch the service with the embedded inspector
        #   ./run.sh --attach   attach to a running service from a terminal
        #   ./run.sh --doctor   check the discovery and attach chain without a terminal
        #   KATALYST_TUI_ENABLED=false ./run.sh

        SCRIPT_DIR="{{D}}( cd "{{D}}( dirname "{{D}}{BASH_SOURCE[0]}" )" && pwd )"
        cd "{{D}}SCRIPT_DIR"

        APP_NAME="{{ARTIFACT_ID}}"
        BIN_FILE="{{D}}SCRIPT_DIR/build/install/{{D}}APP_NAME/bin/{{D}}APP_NAME"

        # Prefer the Gradle wrapper; fall back to a system Gradle if the wrapper jar isn't generated yet.
        if [ -f "{{D}}SCRIPT_DIR/gradle/wrapper/gradle-wrapper.jar" ]; then
            GRADLE="./gradlew"
        elif command -v gradle >/dev/null 2>&1; then
            GRADLE="gradle"
        else
            echo "Neither the Gradle wrapper nor a system 'gradle' was found."
            echo "Install Gradle (brew install gradle / sdk install gradle), then run:"
            echo "  gradle wrapper --gradle-version {{GRADLE_VERSION}}"
            echo "  ./run.sh"
            exit 1
        fi

        build_app() {
            echo "Building {{D}}APP_NAME..."
            "{{D}}GRADLE" installDist
        }

        case "{{D}}{1:-}" in
            --attach|--doctor)
                MODE="{{D}}1"
                shift
                LIB_DIR="{{D}}SCRIPT_DIR/build/install/{{D}}APP_NAME/lib"
                [ -d "{{D}}LIB_DIR" ] || build_app
                JAVA="java"
                if [ -n "{{D}}{JAVA_HOME:-}" ]; then JAVA="{{D}}JAVA_HOME/bin/java"; fi
                if [ "{{D}}MODE" = "--doctor" ]; then
                    exec "{{D}}JAVA" -cp "{{D}}LIB_DIR/*" io.github.darkryh.katalyst.tui.AttachDoctorKt "{{D}}@"
                fi
                if ! [ -t 0 ] || ! [ -t 1 ]; then
                    echo "Attach needs an interactive terminal. Use --doctor to check discovery here." >&2
                    exit 64
                fi
                exec "{{D}}JAVA" --enable-native-access=ALL-UNNAMED -cp "{{D}}LIB_DIR/*" io.github.darkryh.katalyst.tui.MainKt "{{D}}@"
                ;;
        esac

        build_app
        if [ -t 0 ] && [ -t 1 ]; then
            printf '\033[H\033[2J\033[3J'
        fi
        exec "{{D}}BIN_FILE" "{{D}}@"
        """.trimIndent() + "\n"
}
