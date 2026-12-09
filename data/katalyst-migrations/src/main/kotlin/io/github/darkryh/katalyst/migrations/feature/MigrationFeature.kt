package io.github.darkryh.katalyst.migrations.feature

import io.github.darkryh.katalyst.di.feature.KatalystBeanContext
import io.github.darkryh.katalyst.di.feature.KatalystBeanModule
import io.github.darkryh.katalyst.di.feature.KatalystFeature
import io.github.darkryh.katalyst.di.feature.katalystBeanModule
import io.github.darkryh.katalyst.di.lifecycle.StartupWarnings
import io.github.darkryh.katalyst.migrations.sql.SqlMigration
import io.github.darkryh.katalyst.migrations.service.SchemaDiffService
import io.github.darkryh.katalyst.migrations.KatalystMigration
import io.github.darkryh.katalyst.migrations.options.MigrationOptions
import io.github.darkryh.katalyst.migrations.runner.MigrationRunner
import io.github.darkryh.katalyst.migrations.telemetry.MigrationTelemetry
import org.slf4j.LoggerFactory

class MigrationFeature(
    private val options: MigrationOptions
) : KatalystFeature {

    private val logger = LoggerFactory.getLogger(MigrationFeature::class.java)

    override val id: String = "migrations"

    override fun provideBeanModules(): List<KatalystBeanModule> {
        // The telemetry holder is process-global but its failures/running marker describe one boot.
        // Reset before the container is built so an in-process restart cannot inherit old failures.
        MigrationTelemetry.reset()
        return listOf(
            katalystBeanModule {
                single { options }
                single { SchemaDiffService(get(), options.scriptDirectory) }
                single { MigrationRunner(get(), options) }
            }
        )
    }

    override fun onReady(context: KatalystBeanContext) {
        if (!options.runAtStartup) {
            val count = context.getAll<KatalystMigration>().size
            logger.info(
                "Detected {} migration(s) but runAtStartup=false, skipping automatic execution.",
                count
            )
            return
        }

        val migrations = context.getAll<KatalystMigration>()
        if (migrations.isEmpty()) {
            // WARN, not INFO. The migrations feature was switched on deliberately and asked to
            // run at startup; finding nothing to run is a misconfiguration, not routine. This
            // being an INFO line is what let issue #16 ship — a boot with zero migrations
            // executed was indistinguishable from a correct one in the logs.
            logger.warn(
                "Migrations feature is enabled with runAtStartup=true but no KatalystMigration " +
                    "implementations were found. Check that your migrations live under a " +
                    "scanPackages(...) root."
            )
            StartupWarnings.reportWarning(
                "Migrations",
                "Startup migrations are enabled but no implementations were found",
                "Include the migration package in the application's AOT discovery roots",
            )
            return
        }

        migrations.filter { it !is SqlMigration && it.checksum == it.id }.forEach { migration ->
            StartupWarnings.reportWarning(
                "Migrations",
                "[${migration.id}] checksum defaults to id",
                "Override checksum with a stable hash of the migration content",
            )
        }
        logger.info("Running {} migration(s) via Katalyst migrations feature", migrations.size)
        context.get<MigrationRunner>().runMigrations(migrations)
    }
}
