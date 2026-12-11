package io.github.darkryh.katalyst.di.aot

import io.github.darkryh.katalyst.core.annotation.KatalystInternalApi
import io.github.darkryh.katalyst.di.feature.KatalystBeanModule
import io.github.darkryh.katalyst.discovery.model.PlanData

/** Names and counts from the selected AOT plan and the definitions loaded during this boot. */
@KatalystInternalApi
object BootstrapInventory {
    /** Planned graph and primary bean inventory. Secondary aliases do not count as beans. */
    data class Wiring(
        val nodeCount: Int,
        val edgeCount: Int,
        val secondaryBindings: Int,
        val providedTypes: Int,
        val beanCount: Int,
        val tableCount: Int,
        val schemaOnlyTableCount: Int,
        val instantiationOrder: List<String>,
        val features: List<String>,
        val categories: Map<String, Int>,
        val configCount: Int,
    )

    @Volatile private var wiring: Wiring? = null
    @Volatile private var appName: String? = null
    @Volatile private var validationMillis: Long? = null
    @Volatile private var schemaDrift: Int? = null
    @Volatile private var validationFailures = emptyList<io.github.darkryh.katalyst.di.error.ValidationError>()
    @Volatile private var bindingFailure: String? = null

    /** Live dependency validation errors, available during a failed startup. */
    fun validationFailures(): List<io.github.darkryh.katalyst.di.error.ValidationError> = validationFailures

    /** Safe summary of a binding failure during boot. */
    fun bindingFailure(): String? = bindingFailure

    internal fun recordBindingFailure(failure: Exception) {
        // Config exception text may include malformed raw configuration values.
        bindingFailure = "Configuration binding failed (${failure.javaClass.simpleName})"
    }

    /** Milliseconds spent validating the selected plan's dependencies against the live container. */
    fun validationMillis(): Long? = validationMillis

    /** Pending DDL statement count from schema validation, when that policy ran. */
    fun schemaDriftStatements(): Int? = schemaDrift

    internal fun recordValidation(milliseconds: Long, failures: List<io.github.darkryh.katalyst.di.error.ValidationError>) {
        validationFailures = failures.toList()
        validationMillis = milliseconds
    }

    internal fun recordSchemaDrift(statementCount: Int) {
        schemaDrift = statementCount
    }

    /** Returns a read-only boot inventory once the plan has been registered. */
    fun wiring(): Wiring? = wiring

    /** Name from the selected plan's launch archive or its entry-point package. */
    fun applicationName(): String? = appName

    internal fun select(data: PlanData, archiveName: String?) {
        appName = archiveName ?: data.mainClass?.substringBeforeLast('.', "")?.substringAfterLast('.')
            ?.takeIf(String::isNotBlank)
    }

    internal fun record(
        data: PlanData,
        modules: List<KatalystBeanModule>,
        features: List<String>,
    ) {
        val definitions = modules.flatMap { it.definitions }
        val planned = data.components.map { it.name } + (data.tables - data.schemaOnlyTables) + data.configs
        val beans = definitions.map { it.type.java.name to it.qualifier } + planned.map { it to null }
        val deferred = io.github.darkryh.katalyst.di.extension.ExtensionPoints.all
            .filter { it.registrationPhase == io.github.darkryh.katalyst.di.extension.RegistrationPhase.AFTER_COMPONENTS }
            .flatMap { data.categories[it.id].orEmpty() }.distinct()
        wiring = Wiring(
            nodeCount = data.components.size,
            edgeCount = data.components.sumOf { node -> node.dependencies.count { !it.property } },
            secondaryBindings = data.components.flatMap { it.aliases }.distinct().size,
            providedTypes = definitions.map { it.type }.distinct().size,
            beanCount = beans.distinct().size,
            tableCount = data.tables.size,
            schemaOnlyTableCount = data.schemaOnlyTables.size,
            instantiationOrder = data.order + deferred,
            features = features,
            categories = data.categories.mapValues { it.value.size },
            configCount = data.configs.size,
        )
    }

    internal fun reset() {
        wiring = null
        appName = null
        validationMillis = null
        schemaDrift = null
        validationFailures = emptyList()
        bindingFailure = null
    }
}
