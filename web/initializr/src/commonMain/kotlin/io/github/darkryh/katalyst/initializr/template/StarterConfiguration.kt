package io.github.darkryh.katalyst.initializr.template

import io.github.darkryh.katalyst.initializr.model.Engine
import io.github.darkryh.katalyst.initializr.model.Feature
import io.github.darkryh.katalyst.initializr.model.FeatureSelection

/** YAML resources for the generated app, including the overlays selected by KATALYST_PROFILE. */
internal object StarterConfiguration {
    fun base(selection: FeatureSelection): String = buildString {
        appendLine("# Base configuration. Set KATALYST_PROFILE to dev, staging or prod to apply an overlay.")
        appendLine("# Environment overrides use the ${'$'}{VAR:default} syntax.")
        appendLine("ktor:")
        if (selection.isEnabled(Feature.OBSERVABILITY)) {
            appendLine("  application:")
            appendLine("    id: \"{{ARTIFACT_ID}}\" # Name reported in the inspector")
        }
        appendLine(
            """
            deployment:
              host: {{D}}{SERVER_HOST:127.0.0.1}
              port: {{D}}{SERVER_PORT:8080}
              shutdownGracePeriod: {{D}}{SHUTDOWN_GRACE_PERIOD:1000} # ms
              shutdownTimeout: {{D}}{SHUTDOWN_TIMEOUT:5000} # ms
              # Engine thread groups. Engine support varies.
              connectionGroupSize: {{D}}{CONNECTION_GROUP_SIZE:8}
              workerGroupSize: {{D}}{WORKER_GROUP_SIZE:8}
              callGroupSize: {{D}}{CALL_GROUP_SIZE:8}
              # HTTP limits (bytes). Netty applies these parser settings.
              maxInitialLineLength: {{D}}{MAX_INITIAL_LINE_LENGTH:4096}
              maxHeaderSize: {{D}}{MAX_HEADER_SIZE:8192}
              maxChunkSize: {{D}}{MAX_CHUNK_SIZE:8192}
              connectionIdleTimeoutMs: {{D}}{CONNECTION_IDLE_TIMEOUT:180000}
            """.trimIndent().prependIndent("  "),
        )
        if (selection.engine == Engine.JETTY) {
            appendLine(
                """
                    # Optional Jetty thread-pool bounds. Leave empty to let Jetty size its pool.
                    minThreads: {{D}}{JETTY_MIN_THREADS:}
                    maxThreads: {{D}}{JETTY_MAX_THREADS:}
                """.trimIndent().prependIndent("    "),
            )
        }

        if (selection.isEnabled(Feature.PERSISTENCE)) {
            appendLine()
            appendLine(DATABASE)
        }

        if (selection.enabled.any { it in configuredFeatures }) {
            appendLine()
            appendLine("# Settings read by the sample application.")
            appendLine("starter:")
            if (selection.isEnabled(Feature.MIGRATIONS)) {
                appendLine("  migrations:")
                appendLine("    schema-table: {{D}}{MIGRATIONS_SCHEMA_TABLE:katalyst_schema_migrations} # History table")
            }
            if (selection.isEnabled(Feature.SCHEDULER)) {
                appendLine("  heartbeat:")
                appendLine("    interval-seconds: {{D}}{HEARTBEAT_INTERVAL_SECONDS:30} # Sample job cadence")
            }
            if (selection.isEnabled(Feature.WEBSOCKETS)) {
                appendLine("  websockets:")
                appendLine("    timeout-seconds: {{D}}{WEBSOCKET_TIMEOUT_SECONDS:15}")
                appendLine("    max-frame-bytes: {{D}}{WEBSOCKET_MAX_FRAME_BYTES:65536} # Maximum incoming frame")
            }
        }

        if (selection.isEnabled(Feature.OBSERVABILITY)) {
            appendLine()
            appendLine("# Telemetry and the embedded inspector default to enabled. They read environment")
            appendLine("# variables or JVM properties. See README.md for the runtime flags.")
        }
    }

    val dev: String =
        """
        # Local development. Unspecified keys inherit from application.yaml.
        ktor:
          deployment:
            connectionGroupSize: {{D}}{CONNECTION_GROUP_SIZE:2}
            workerGroupSize: {{D}}{WORKER_GROUP_SIZE:2}
            callGroupSize: {{D}}{CALL_GROUP_SIZE:2}
        """.trimIndent() + "\n"

    fun staging(selection: FeatureSelection): String = deploymentProfile(
        name = "Staging",
        shutdownGrace = 2_000,
        shutdownTimeout = 10_000,
        selection = selection,
    )

    fun prod(selection: FeatureSelection): String = deploymentProfile(
        name = "Production",
        shutdownGrace = 5_000,
        shutdownTimeout = 30_000,
        selection = selection,
    )

    private fun deploymentProfile(
        name: String,
        shutdownGrace: Int,
        shutdownTimeout: Int,
        selection: FeatureSelection,
    ): String = buildString {
        appendLine("# $name overlay. Unspecified keys inherit from application.yaml.")
        appendLine("ktor:")
        appendLine("  deployment:")
        appendLine("    host: {{D}}{SERVER_HOST:0.0.0.0}")
        appendLine("    shutdownGracePeriod: {{D}}{SHUTDOWN_GRACE_PERIOD:$shutdownGrace}")
        appendLine("    shutdownTimeout: {{D}}{SHUTDOWN_TIMEOUT:$shutdownTimeout}")
        if (selection.isEnabled(Feature.PERSISTENCE)) {
            appendLine()
            appendLine(
                """
                # Set DB_URL, DB_USERNAME and DB_PASSWORD for the deployed database.
                database:
                  url: {{D}}{DB_URL}
                  username: {{D}}{DB_USERNAME}
                  password: {{D}}{DB_PASSWORD}
                  driver: {{D}}{DB_DRIVER:org.postgresql.Driver}
                  pool:
                    maxSize: {{D}}{DB_MAX_POOL:20}
                    minIdle: {{D}}{DB_MIN_IDLE:2}
                """.trimIndent(),
            )
        }
    }

    private val configuredFeatures = setOf(Feature.MIGRATIONS, Feature.SCHEDULER, Feature.WEBSOCKETS)

    private val DATABASE =
        """
        # The local database is in memory. Set DB_URL, DB_DRIVER, DB_USERNAME and DB_PASSWORD
        # to use a persistent database. Both H2 and PostgreSQL drivers ship with the starter.
        database:
          url: {{D}}{DB_URL:jdbc:h2:mem:{{ARTIFACT_ID}};MODE=PostgreSQL;DB_CLOSE_DELAY=-1}
          username: {{D}}{DB_USERNAME:sa}
          password: {{D}}{DB_PASSWORD:}
          driver: {{D}}{DB_DRIVER:org.h2.Driver}
          pool:
            maxSize: {{D}}{DB_MAX_POOL:10}
            minIdle: {{D}}{DB_MIN_IDLE:1}
            connectionTimeout: {{D}}{DB_TIMEOUT:30000} # ms
            idleTimeout: {{D}}{DB_IDLE_TIMEOUT:600000} # ms
            maxLifetime: {{D}}{DB_MAX_LIFETIME:1800000} # ms
            poolName: {{D}}{DB_POOL_NAME:katalyst-pool}
            keepaliveTime: {{D}}{DB_KEEPALIVE_TIME:0} # ms, 0 disables idle connection checks
            leakDetectionThreshold: {{D}}{DB_LEAK_DETECTION_THRESHOLD:0} # ms, 0 disables leak logging
            # validationTimeout defaults to the lesser of connectionTimeout and 5000 ms.
        transaction:
          logging:
            enabled: {{D}}{TRANSACTION_LOGGING_ENABLED:false} # Verbose transaction phase logs
        """.trimIndent()
}
