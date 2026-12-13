package io.github.darkryh.katalyst.di.internal

import io.github.darkryh.katalyst.di.aot.LinkedMembers
import io.github.darkryh.katalyst.di.aot.LoadedPlan
import io.github.darkryh.katalyst.core.component.Component
import io.github.darkryh.katalyst.core.component.Service
import io.github.darkryh.katalyst.core.di.KatalystContainer
import io.github.darkryh.katalyst.core.exception.DependencyInjectionException
import io.github.darkryh.katalyst.core.persistence.SchemaTable
import io.github.darkryh.katalyst.core.persistence.Table
import io.github.darkryh.katalyst.di.extension.ExtensionPoints
import io.github.darkryh.katalyst.di.feature.KatalystBeanEngine
import io.github.darkryh.katalyst.events.EventHandler
import io.github.darkryh.katalyst.ktor.KtorModule
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import io.github.darkryh.katalyst.di.lifecycle.StartupHook
import io.github.darkryh.katalyst.di.lifecycle.StartupHookRegistry
import io.github.darkryh.katalyst.di.lifecycle.ReadyHook
import io.github.darkryh.katalyst.di.lifecycle.ReadyHookRegistry
import io.github.darkryh.katalyst.di.lifecycle.ShutdownHook
import io.github.darkryh.katalyst.di.lifecycle.ShutdownHookRegistry
import io.github.darkryh.katalyst.migrations.KatalystMigration
import io.github.darkryh.katalyst.repositories.CrudRepository
import io.github.darkryh.katalyst.repositories.Identifiable
import io.ktor.server.application.*
import io.ktor.server.routing.*
import org.jetbrains.exposed.v1.core.Table as ExposedTable
import org.slf4j.LoggerFactory
import java.lang.reflect.Modifier
import kotlin.reflect.KClass

private val logger = LoggerFactory.getLogger("AutoBindingRegistrar")

/**
 * Registration engine for the components, tables and routes a Katalyst boot plan selected.
 *
 * Discovery happens when the application is built (see the Katalyst Gradle plugin); this class only
 * turns the plan's decisions into container registrations: route functions are installed in the
 * plan's order, tables are instantiated for schema initialisation, and every component instance is
 * registered with its primary and secondary bindings.
 *
 * **Registered component types:**
 * - [CrudRepository] implementations (data access layer)
 * - [Component] implementations (general framework components)
 * - [Table] implementations (database schema definitions)
 * - [KtorModule] implementations (HTTP routing and middleware)
 * - [EventHandler] implementations (event-driven logic)
 * - Route extension functions (Ktor routing DSL functions)
 *
 * **Thread Safety:**
 * Not thread-safe. Should only be called once during application startup.
 *
 * @param container The active Katalyst container to resolve components from
 * @param beanEngine The installed bean engine that owns native registration
 */
class AutoBindingRegistrar(
    private val container: KatalystContainer,
    private val beanEngine: KatalystBeanEngine,
) {

    companion object {
        /**
         * Resets the secondary type ownership tracking.
         *
         * Bootstrap and shutdown reset [SecondaryTypeOwnerRegistry] through
         * [io.github.darkryh.katalyst.di.registry.RegistryManager]; this remains for tests that
         * register instances directly without going through a bootstrap.
         */
        fun resetSecondaryTypeTracking() {
            SecondaryTypeOwnerRegistry.reset()
            logger.debug("Secondary type ownership tracking reset")
        }
    }

    internal fun registerPlannedRoutes(plan: LoadedPlan, members: LinkedMembers) {
        plan.data.routes.forEach { route ->
            val installer = plan.routeInstaller(route, container) ?: members.route(route, container)
            val module = DirectRouteFunctionModule(route.order, route.applicationReceiver, installer) {
                "${route.owner}.${route.name}${route.descriptor}"
            }
            registerRouteModule(route.owner, route.name, module)
        }
    }

    private fun registerRouteModule(owner: String, name: String, module: KtorModule) {
        KtorModuleRegistry.register(module)
        logger.info("Registered route function {}.{} as Ktor module", owner, name)
    }

    /**
     * Instantiates and registers the Exposed table definitions the plan selected.
     *
     * Mapped tables are also registered under their concrete type in the active container.
     */
    internal fun registerPlannedTables(plan: LoadedPlan) {
        val tables = instantiateTables(plan, plan.data.tables.map { plan.type(it).java })
        registerDiscoveredTables(tables, plan.data.schemaOnlyTables)
    }

    private fun registerDiscoveredTables(tables: Map<KClass<*>, ExposedTable>, schemaOnlyTables: Set<String>) {
        tables.forEach { (tableClass, instance) ->
            try {
                val schemaOnly = tableClass.java.name in schemaOnlyTables
                if (!schemaOnly) {
                    registerInstance(instance, primaryType = tableClass, secondaryTypes = emptyList())
                }
                TableRegistry.register(instance)
                val marker = if (schemaOnly) "SchemaTable" else "Table"
                logger.info("Registered Exposed table {} with {} marker interface", tableClass.qualifiedName, marker)
            } catch (e: Exception) {
                logger.error(
                    "Failed to register Exposed table {}: {}",
                    tableClass.qualifiedName,
                    e.message
                )
                throw e
            }
        }
    }

    private fun instantiateTables(plan: LoadedPlan, candidates: List<Class<*>>): Map<KClass<*>, ExposedTable> {
        val results = mutableMapOf<KClass<*>, ExposedTable>()
        return try {
            candidates.forEachIndexed { index, candidate ->
                runCatching {
                    val kClass = candidate.kotlin
                    val site = plan.data.tableSites[index]
                    val instance = when {
                        site != PlanFormat.NO_CALL_SITE -> plan.table(site)
                        SchemaTable::class.java.isAssignableFrom(candidate) -> candidate.schemaTableInstance()
                        else -> candidate.instantiateTable()
                    }

                    if (instance is Table<*, *>) validateTableEntityIsIdentifiable(kClass)
                    results[kClass] = instance as ExposedTable
                }.onFailure { error ->
                    logger.warn("Could not instantiate table {}; its schema cannot be initialized", candidate.name, error)
                    throw IllegalStateException("Could not instantiate table ${candidate.name}: ${error.message}", error)
                }
            }

            results
        } catch (e: Exception) {
            throw IllegalStateException("Exposed table discovery failed", e)
        }
    }

    /**
     * Validates that a table's generic Entity type implements [io.github.darkryh.katalyst.repositories.Identifiable].
     *
     * This is a runtime validation that complements compile-time type checking.
     * The [Table] interface now requires Entity to implement [io.github.darkryh.katalyst.repositories.Identifiable],
     * but this validation provides helpful diagnostic logging if the constraint
     * is somehow violated.
     *
     * @param kClass The Kotlin class of the table
     */
    private fun validateTableEntityIsIdentifiable(kClass: KClass<*>) {
        try {
            // The entity is answered from the JVM generic signature of `Table<Id, Entity>`; a signature that does
            // not name it (a raw supertype, or no `Table` supertype at all) is not validated.
            when (val quick = quickTableEntity(kClass.java)) {
                is QuickEntity.Absent -> return
                is QuickEntity.Found -> reportTableEntity(kClass.java.simpleName, quick.type)
            }
        } catch (e: Exception) {
            // Silently ignore if we can't validate (e.g., class loading issues)
            logger.debug("Could not validate Identifiable constraint for {}: {}", kClass.simpleName, e.message)
        }
    }

    private sealed interface QuickEntity {
        data object Absent : QuickEntity
        class Found(val type: Class<*>) : QuickEntity
    }

    /** First direct supertype named `Table` (superclass, then interfaces), with its entity type argument. */
    private fun quickTableEntity(type: Class<*>): QuickEntity {
        val supertypes = listOfNotNull(type.genericSuperclass) + type.genericInterfaces
        for (supertype in supertypes) {
            val raw = when (supertype) {
                is Class<*> -> supertype
                is java.lang.reflect.ParameterizedType -> supertype.rawType as? Class<*> ?: return QuickEntity.Absent
                else -> return QuickEntity.Absent
            }
            if (raw.simpleName != "Table") continue
            if (supertype is Class<*>) return QuickEntity.Absent
            val entity = (supertype as java.lang.reflect.ParameterizedType).actualTypeArguments.getOrNull(1)
                ?: return QuickEntity.Absent
            return erasedJvmType(entity)?.let(QuickEntity::Found) ?: QuickEntity.Absent
        }
        return QuickEntity.Absent
    }

    private fun erasedJvmType(type: java.lang.reflect.Type): Class<*>? = when (type) {
        is Class<*> -> type
        is java.lang.reflect.ParameterizedType -> type.rawType as? Class<*>
        is java.lang.reflect.TypeVariable<*> -> type.bounds.mapNotNull(::erasedJvmType).let { bounds ->
            bounds.firstOrNull { !it.isInterface } ?: bounds.firstOrNull()
        }
        is java.lang.reflect.WildcardType -> (type.lowerBounds.firstOrNull() ?: type.upperBounds.firstOrNull())
            ?.takeUnless { it == Any::class.java }?.let(::erasedJvmType)
        is java.lang.reflect.GenericArrayType -> erasedJvmType(type.genericComponentType)?.arrayType()
        else -> null
    }

    private fun reportTableEntity(tableName: String?, entity: Class<*>) {
        if (!Identifiable::class.java.isAssignableFrom(entity)) {
            logger.warn(
                "⚠️  Table {} declares entity type {} which does NOT implement Identifiable<Id>. " +
                "Repositories will fail at runtime. " +
                "Update table declaration to: Table<Id, {}>",
                tableName,
                entity.simpleName,
                entity.simpleName
            )
        } else if (logger.isDebugEnabled) {
            logger.debug(
                "✓ Table {} entity type {} correctly implements Identifiable<Id>",
                tableName,
                entity.simpleName,
            )
        }
    }

    /**
     * Instantiates a table that generated code cannot reach because its field or constructor is private.
     *
     * Handles both Kotlin objects and regular classes:
     * - Objects: accesses the static INSTANCE field
     * - Classes: calls the no-arg constructor
     *
     * Failures are **propagated**, never swallowed: the caller reports them. Returning null here
     * is what made a table with a throwing constructor disappear without a single log line.
     *
     * @return Instance of the class
     * @throws Throwable whatever the object initialiser or the no-arg constructor raised
     */
    private fun Class<*>.schemaTableInstance(): ExposedTable {
        // A companion object's singleton field is declared on the enclosing class.
        val field = if (isKotlinObject()) getDeclaredField("INSTANCE") else
            declaringClass?.let { owner -> runCatching { owner.getDeclaredField(simpleName) }.getOrNull() }
        require(ExposedTable::class.java.isAssignableFrom(this) &&
            field != null && Modifier.isStatic(field.modifiers) && field.type == this
        ) { "$name implements SchemaTable and must be a Kotlin object that extends Exposed Table" }
        return field.apply { isAccessible = true }.get(null) as ExposedTable
    }

    private fun Class<*>.instantiateTable(): Any =
        when {
            isKotlinObject() -> getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
            else -> try {
                getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            } catch (error: java.lang.reflect.InvocationTargetException) {
                // Report what the constructor actually threw, not the reflection wrapper - an
                // InvocationTargetException carries a null message.
                throw error.targetException ?: error
            }
        }

    /**
     * Checks if a class is a Kotlin object declaration.
     *
     * Kotlin objects have a static INSTANCE field generated by the compiler.
     *
     * @return true if this is a Kotlin object, false otherwise
     */
    private fun Class<*>.isKotlinObject(): Boolean =
        try {
            getDeclaredField("INSTANCE")
            true
        } catch (_: NoSuchFieldException) {
            false
        }

    /**
     * Registers a component instance with multi-type binding.
     *
     * Creates a singleton definition with:
     * - Primary type: the main component type
     * - Secondary types: additional interfaces for polymorphic resolution
     *
     * All types are registered to resolve to the same instance, enabling
     * dependency injection by any of the component's interfaces.
     *
     * **Collision Detection:**
     * By default secondary type bindings are strict single-owner mappings.
     * If a secondary type is already bound to a different primary type, this method
     * throws a [DependencyInjectionException] to fail-fast on ambiguous bindings.
     *
     * Selected lifecycle extension points (such as [StartupHook], [ReadyHook] and
     * [ShutdownHook]) are treated as multibinding types and are
     * tracked via dedicated registries instead of Koin secondary key mappings.
     *
     * @param instance The component instance to register
     * @param primaryType The primary class type for registration
     * @param secondaryTypes Additional interface types for polymorphic binding
     * @throws DependencyInjectionException if a secondary type collision is detected
     */
    internal fun registerInstance(
        instance: Any,
        primaryType: KClass<*>,
        secondaryTypes: List<KClass<*>>
    ) {
        if (logger.isDebugEnabled) {
            logger.debug(
                "Registering {} with secondary bindings: {}",
                primaryType.qualifiedName,
                secondaryTypes.joinToString { it.qualifiedName ?: it.simpleName.orEmpty() }
            )
        }

        // Multibinding markers are derived from the instance rather than taken from
        // `secondaryTypes`: the caller computed those by walking DIRECT supertypes, which
        // silently misses any marker reached through an abstract intermediate. A migration
        // written as `class AddUsers : SqlMigration()` has exactly one direct supertype —
        // the abstract class — so KatalystMigration never appears there.
        val derivedMultiTypes = ExtensionPoints.multiBindingTypesOf(instance)
        val singleBindingTypes = secondaryTypes.filterNot { ExtensionPoints.isMultiBinding(it) }
        val multiBindingTypes =
            (secondaryTypes.filter { ExtensionPoints.isMultiBinding(it) } + derivedMultiTypes)
                .distinct()

        // Check for secondary type collisions BEFORE registering
        singleBindingTypes.forEach { type ->
            val existingOwner = SecondaryTypeOwnerRegistry.ownerOf(type)
            if (existingOwner != null && existingOwner != primaryType) {
                throw DependencyInjectionException(
                    buildString {
                        appendLine("Secondary type binding collision detected!")
                        appendLine()
                        appendLine("Interface: ${type.simpleName} (${type.qualifiedName})")
                        appendLine("Already provided by: ${existingOwner.simpleName}")
                        appendLine("Conflicting provider: ${primaryType.simpleName}")
                        appendLine()
                        appendLine("Resolution options:")
                        appendLine("  1. Use @Qualifier annotations to distinguish implementations")
                        appendLine("  2. Remove one of the conflicting implementations")
                        appendLine("  3. Inject by concrete type instead of interface")
                        appendLine("  4. Create a wrapper interface specific to each implementation")
                    }
                )
            }
        }

        // Track ownership of secondary types
        singleBindingTypes.forEach { type ->
            SecondaryTypeOwnerRegistry.claim(type, primaryType)
        }

        if (instance is StartupHook) {
            StartupHookRegistry.register(instance)
        }
        if (instance is ReadyHook) {
            ReadyHookRegistry.register(instance)
        }
        if (instance is ShutdownHook) {
            ShutdownHookRegistry.register(instance)
        }

        // Multibinding markers ARE registered as container secondary types. The container
        // resolves several instances sharing one unqualified secondary type correctly via
        // `getAll`; only single-resolution `get` is ambiguous, and that is what the
        // collision check above guards. Registering them is what makes
        // `getAll<KatalystMigration>()` and friends return anything at all.
        beanEngine.registerInstance(instance, primaryType, singleBindingTypes + multiBindingTypes)

        if (multiBindingTypes.isNotEmpty()) {
            logger.debug(
                "Registered multibinding types on {}: {}",
                primaryType.simpleName,
                multiBindingTypes.joinToString { it.simpleName.orEmpty() }
            )
        }
    }
}

private class DirectRouteFunctionModule(
    override val order: Int,
    private val applicationReceiver: Boolean,
    private val installer: (Any) -> Unit,
    private val method: () -> String,
) : KtorModule, RouteModuleMarker {
    override val routeName: String get() = method()

    override fun install(application: Application) {
        try {
            if (applicationReceiver) installer(application)
            else application.routing { installer(this) }
        } catch (e: Exception) {
            throw DependencyInjectionException("Failed to invoke route function ${method()}: ${e.message}", e)
        }
    }
}
