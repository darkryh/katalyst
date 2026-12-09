package io.github.darkryh.katalyst.telemetry.capture

import io.github.darkryh.katalyst.config.DatabaseConfig
import io.github.darkryh.katalyst.core.di.KatalystContainerProvider
import io.github.darkryh.katalyst.core.di.getOrNull
import io.github.darkryh.katalyst.database.DatabaseFactory
import io.github.darkryh.katalyst.repositories.RepositoryTelemetry
import io.github.darkryh.katalyst.telemetry.model.PersistenceSnapshot
import io.github.darkryh.katalyst.telemetry.model.PoolSnapshot
import io.github.darkryh.katalyst.telemetry.store.TelemetryStore

class PersistenceCapturer : SubsystemCapturer {

    override val id: String = "persistence"

    override fun install(store: TelemetryStore) {
        val initial = RepositoryTelemetry.counts()
        store.persistenceProvider = { snapshot(initial) }
    }

    private fun snapshot(initial: RepositoryTelemetry.Counts): PersistenceSnapshot {
        val container = KatalystContainerProvider.currentOrNull()
            ?: return PersistenceSnapshot(databaseConfigured = false)

        // Absent when the DB is not configured or the container is not yet fully wired.
        val factory = container.getOrNull<DatabaseFactory>()
            ?: return PersistenceSnapshot(databaseConfigured = false)

        val config = container.getOrNull<DatabaseConfig>()
        val pool = factory.poolSnapshot()

        val counts = RepositoryTelemetry.counts()
        return PersistenceSnapshot(
            databaseConfigured = true,
            saveCount = counts.saves - initial.saves,
            insertBranch = counts.inserts - initial.inserts,
            updateBranch = counts.updates - initial.updates,
            updateToInsertFallback = counts.fallbacks - initial.fallbacks,
            findByIdHits = counts.hits - initial.hits,
            findByIdMisses = counts.misses - initial.misses,
            deleteCount = counts.deletes - initial.deletes,
            mappingValidationFailures = counts.invalidMappings - initial.invalidMappings,
            sqlFailures = counts.sqlFailures - initial.sqlFailures,
            pool = PoolSnapshot(
                active = pool.active,
                idle = pool.idle,
                pending = pool.pending,
                total = pool.total,
                maxPoolSize = config?.maxPoolSize ?: 0,
                minIdle = config?.minIdleConnections ?: 0,
                closed = pool.closed,
                liveDataSourceCount = DatabaseFactory.liveDataSourceCount(),
                connectionTimeouts = factory.connectionTimeoutCount(),
            ),
        )
    }
}
