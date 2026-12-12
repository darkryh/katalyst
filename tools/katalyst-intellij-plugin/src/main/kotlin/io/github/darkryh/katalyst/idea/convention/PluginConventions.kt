package io.github.darkryh.katalyst.idea.convention

/**
 * The Katalyst discovery contract, as needed by the IDE.
 *
 * This is a deliberate, vendored mirror of `io.github.darkryh.katalyst.conventions.KatalystConventions`
 * from the `katalyst-conventions` module. The plugin is a separate composite build (it applies the
 * IntelliJ Platform Gradle plugin and is not a normal library), so rather than wire a cross-build
 * project dependency we copy the small, closed set of constants here.
 *
 * Keep this in sync with `katalyst-conventions`. The surface is intentionally small — the DSL
 * function names and a handful of marker FQNs — so drift is easy to spot and cheap to fix; the
 * canonical module remains the single source of truth, and the linker carries a contract
 * test that fails if any of these FQNs stop resolving.
 */
internal object PluginConventions {

    const val SERVICE = "io.github.darkryh.katalyst.core.component.Service"
    const val COMPONENT = "io.github.darkryh.katalyst.core.component.Component"
    const val CRUD_REPOSITORY = "io.github.darkryh.katalyst.repositories.CrudRepository"
    const val TABLE = "io.github.darkryh.katalyst.core.persistence.Table"
    const val SCHEMA_TABLE = "io.github.darkryh.katalyst.core.persistence.SchemaTable"
    const val EXPOSED_TABLE = "org.jetbrains.exposed.v1.core.Table"
    const val EVENT_HANDLER = "io.github.darkryh.katalyst.events.EventHandler"
    const val KTOR_MODULE = "io.github.darkryh.katalyst.ktor.KtorModule"
    const val KATALYST_MIGRATION = "io.github.darkryh.katalyst.migrations.KatalystMigration"
    const val APPLICATION_INITIALIZER = "io.github.darkryh.katalyst.di.lifecycle.StartupHook"
    const val APPLICATION_READY_INITIALIZER = "io.github.darkryh.katalyst.di.lifecycle.ReadyHook"
    const val READINESS_CHECK = "io.github.darkryh.katalyst.core.lifecycle.ReadinessCheck"
    const val CONFIG_BINDING = "io.github.darkryh.katalyst.config.provider.ConfigBinding"
    const val SCHEDULER_JOB_HANDLE = "io.github.darkryh.katalyst.scheduler.job.SchedulerJobHandle"

    /** Marker annotation (applied to a plain class), recognised in addition to [markerInterfaces]. */
    const val CONFIG_PREFIX = "io.github.darkryh.katalyst.config.provider.ConfigPrefix"

    /** Marker interfaces whose implementations are Katalyst-managed (never "unused"). */
    val markerInterfaces: List<String> = listOf(
        SERVICE,
        COMPONENT,
        CRUD_REPOSITORY,
        TABLE,
        SCHEMA_TABLE,
        EVENT_HANDLER,
        KTOR_MODULE,
        KATALYST_MIGRATION,
        APPLICATION_INITIALIZER,
        APPLICATION_READY_INITIALIZER,
        READINESS_CHECK,
        CONFIG_BINDING,
    )

    /** Marker annotations whose presence makes a class Katalyst-managed (never "unused"). */
    val markerAnnotations: Set<String> = setOf(
        CONFIG_PREFIX,
    )

    const val DSL_ROUTING = "katalystRouting"
    const val DSL_READINESS = "katalystReadiness"
    const val DSL_WEBSOCKETS = "katalystWebSockets"
    const val DSL_EXCEPTION_HANDLER = "katalystExceptionHandler"
    const val DSL_MIDDLEWARE = "katalystMiddleware"

    val dslMethodNames: Set<String> = setOf(
        DSL_ROUTING,
        DSL_READINESS,
        DSL_WEBSOCKETS,
        DSL_EXCEPTION_HANDLER,
        DSL_MIDDLEWARE,
    )

    /** Dotted package-qualified names of the file classes that declare the DSL functions. */
    val dslOwnerQualifiedNames: Set<String> = setOf(
        "io.github.darkryh.katalyst.ktor.builder.RoutingBuilderKt",
        "io.github.darkryh.katalyst.ktor.builder.ReadinessBuilderKt",
        "io.github.darkryh.katalyst.ktor.websocket.WebSocketBuilderKt",
        "io.github.darkryh.katalyst.websockets.builder.WebSocketBuilderKt",
        "io.github.darkryh.katalyst.ktor.builder.ExceptionHandlerBuilderKt",
        "io.github.darkryh.katalyst.ktor.middleware.MiddlewareKt",
    )
}
