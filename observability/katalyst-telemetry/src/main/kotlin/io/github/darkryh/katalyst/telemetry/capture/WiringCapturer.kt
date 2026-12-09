package io.github.darkryh.katalyst.telemetry.capture

import io.github.darkryh.katalyst.core.di.KatalystContainerProvider
import io.github.darkryh.katalyst.core.di.getOrNull
import io.github.darkryh.katalyst.di.KtorInstallationReport
import io.github.darkryh.katalyst.di.aot.BootstrapInventory
import io.github.darkryh.katalyst.di.config.ServerConfiguration
import io.github.darkryh.katalyst.di.feature.KatalystBeanEngines
import io.github.darkryh.katalyst.di.error.CircularDependencyError
import io.github.darkryh.katalyst.di.error.FeatureProvidedTypeError
import io.github.darkryh.katalyst.di.error.MissingDependencyError
import io.github.darkryh.katalyst.di.error.SecondaryTypeBindingError
import io.github.darkryh.katalyst.di.error.ValidationError
import io.github.darkryh.katalyst.di.error.WellKnownPropertyError
import io.github.darkryh.katalyst.di.internal.ServiceRegistry
import io.github.darkryh.katalyst.di.lifecycle.ReadyHookRegistry
import io.github.darkryh.katalyst.di.lifecycle.StartupHookRegistry
import io.github.darkryh.katalyst.telemetry.model.DiscoverySnapshot
import io.github.darkryh.katalyst.telemetry.model.LiveRegistries
import io.github.darkryh.katalyst.telemetry.model.WiringSnapshot
import io.github.darkryh.katalyst.telemetry.model.ValidationErrorEntry
import io.github.darkryh.katalyst.telemetry.store.TelemetryStore

/** Reports the linked plan and the inventories used by the running application. */
class WiringCapturer : SubsystemCapturer {
    override val id: String = "wiring"

    override fun install(store: TelemetryStore) {
        store.wiringProvider = {
            val inventory = BootstrapInventory.wiring()
            val container = KatalystContainerProvider.currentOrNull()
            val installation = container?.getOrNull<ServerConfiguration>()?.engine?.application
                ?.let(KtorInstallationReport::snapshot)
            val errors = BootstrapInventory.validationFailures()
            WiringSnapshot(
                nodeCount = inventory?.nodeCount ?: 0,
                edgeCount = inventory?.edgeCount ?: 0,
                secondaryBindings = inventory?.secondaryBindings ?: 0,
                koinProvidedTypes = inventory?.providedTypes ?: 0,
                isValid = inventory != null,
                validationMs = BootstrapInventory.validationMillis(),
                totalErrors = errors.size,
                errorsByKind = errors.groupingBy { it.javaClass.simpleName }.eachCount(),
                validationErrors = errors.take(128).map(::validationEntry),
                instantiationOrder = inventory?.instantiationOrder.orEmpty(),
                discovery = inventory?.let {
                    DiscoverySnapshot(
                        perCategoryCounts = it.categories,
                        totalTypes = it.instantiationOrder.size,
                        emptyDiscoveries = it.categories.filterValues { count -> count == 0 }.keys.toList(),
                    )
                },
                registries = LiveRegistries(
                    containerReady = container != null,
                    activeEngineId = KatalystBeanEngines.activeOrNull()?.id,
                    beanCount = inventory?.beanCount ?: 0,
                    serviceCount = ServiceRegistry.count(),
                    tableCount = inventory?.tableCount ?: 0,
                    ktorModuleCount = installation?.entries?.count { it.installed } ?: 0,
                    startupHooks = StartupHookRegistry.getAll().size,
                    readyHooks = ReadyHookRegistry.getAll().size,
                    features = inventory?.features.orEmpty(),
                ),
            )
        }
    }

    internal fun validationEntry(error: ValidationError): ValidationErrorEntry {
        val dependency = when (error) {
            is MissingDependencyError -> error.requiredType
            is SecondaryTypeBindingError -> error.requiredType
            is FeatureProvidedTypeError -> error.requiredType
            is WellKnownPropertyError -> error.propertyType
            else -> null
        }
        return ValidationErrorEntry(
            kind = error.javaClass.simpleName,
            component = error.component.java.name,
            requiredType = dependency?.java?.name,
            message = error.message,
            suggestion = error.suggestion?.takeIf(String::isNotBlank),
            cyclePath = (error as? CircularDependencyError)?.cycle.orEmpty().map { it.java.name },
        )
    }
}
