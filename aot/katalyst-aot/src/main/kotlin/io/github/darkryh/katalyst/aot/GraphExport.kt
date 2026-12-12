package io.github.darkryh.katalyst.aot

import io.github.darkryh.katalyst.conventions.KatalystConventions as Names
import io.github.darkryh.katalyst.discovery.model.DiscoveryRules
import io.github.darkryh.katalyst.discovery.model.PlanData
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.objectweb.asm.Type
import java.io.File

internal object GraphExport {
    private val json = Json { prettyPrint = true }

    fun write(file: File, plan: PlanData, artifact: (String) -> String? = { null }) {
        fun source(name: String): Map<String, String> =
            artifact(name)?.let { mapOf("artifact" to it) }.orEmpty()
        val byName = plan.components.associateBy { it.name }
        val kinds = listOf("REPOSITORY", "COMPONENT", "SERVICE", "EVENT_HANDLER", "COMPONENT", "MIGRATION",
            "INITIALIZER", "INITIALIZER", "INITIALIZER", "COMPONENT")
        val graph = buildJsonObject {
            put("schemaVersion", 1)
            put("scanPackages", buildJsonArray { plan.roots.forEach { add(it) } })
            put("nodes", buildJsonArray {
                for ((category, kind) in DiscoveryRules.categories.zip(kinds)) {
                    for (name in plan.categories[category.id].orEmpty()) {
                        val row = byName.getValue(name)
                        add(node(name, kind, "IMPLEMENTS_MARKER", category.marker, buildMap {
                            putAll(source(name))
                            put("primaryKey", row.name)
                            put("secondaryKeys", (row.aliases + row.multiBindings).joinToString(","))
                            row.constructorDescriptor?.let { put("descriptor", it) }
                            row.fallback?.let { put("reflectiveFallback", it) }
                        }))
                    }
                }
                for (type in plan.configs) {
                    add(node(type, "CONFIG_LOADER", "ANNOTATED_MARKER", "Automatic config binding", source(type)))
                }
                for (type in plan.tables) {
                    add(if (type in plan.schemaOnlyTables) {
                        node(type, "TABLE", "IMPLEMENTS_MARKER", Names.SCHEMA_TABLE, source(type))
                    } else {
                        node(type, "TABLE", "DUAL_BOUND_TABLE", Names.EXPOSED_TABLE, source(type))
                    })
                }
                for (route in plan.routes) add(node(
                    route.owner + "#" + route.name, "ROUTE", "CALLS_ROUTING_DSL", "Calls Katalyst routing DSL",
                    source(route.owner) + mapOf("owner" to route.owner, "descriptor" to route.descriptor, "installOrder" to route.order.toString(),
                        "receiverType" to Type.getArgumentTypes(route.descriptor).first().className,
                        "invocation" to if (route.installer == PlanFormat.NO_CALL_SITE) "reflective" else "direct"),
                ))
            })
            put("dependencies", buildJsonArray {
                for (row in plan.components) for (dependency in row.dependencies) {
                    add(buildJsonObject {
                        put("from", row.name)
                        put("to", dependency.type)
                        put("parameterName", dependency.name ?: "param")
                        put("optional", dependency.optional)
                        put("resolvable", !dependency.open)
                        put("source", if (dependency.property) "WELL_KNOWN_PROPERTY" else "CONSTRUCTOR")
                        put("nullable", dependency.nullable)
                        dependency.qualifier?.let { put("qualifier", it) }
                    })
                }
            })
            put("diagnostics", buildJsonArray { diagnostics(plan).forEach { add(it) } })
            put("registrationOrder", buildJsonArray { plan.order.forEach { add(it) } })
        }
        file.parentFile.mkdirs()
        file.writeText(json.encodeToString(JsonObject.serializer(), graph) + "\n")
    }

    /**
     * What the linker could not fail the build for but a reader should see: a binding key claimed by several components,
     * a constructor parameter with no binding in the linked classes, and a type that is bound reflectively because no
     * direct constructor call was generated. Cycles and uninstantiable required types fail the link instead.
     */
    private fun diagnostics(plan: PlanData): List<JsonObject> = buildList {
        val claims = plan.components.flatMap { row -> row.aliases.map { it to row.name } }.groupBy({ it.first }, { it.second })
        for ((key, owners) in claims.toSortedMap()) {
            val distinct = owners.distinct()
            if (distinct.size > 1) add(diagnostic(
                "WARNING", "DUPLICATE_BINDING", "Binding $key is claimed by ${distinct.sorted().joinToString()}",
                key, "Qualify one of the bindings or remove the shared supertype from one component.",
            ))
        }
        for (row in plan.components) for (dependency in row.dependencies) {
            if (dependency.open && !dependency.optional && !dependency.nullable) add(diagnostic(
                "WARNING", "MISSING_DEPENDENCY",
                "${row.name} needs ${dependency.type}, which no linked class binds; it must be supplied at boot",
                row.name, "Add the binding to a scanned package or register it from a feature.",
            ))
        }
        for (row in plan.components) if (!row.instantiable) add(diagnostic(
            "WARNING", "UNINSTANTIABLE_TYPE", "${row.name} has no constructor the container can call", row.name, null,
        ))
    }

    private fun diagnostic(severity: String, kind: String, message: String, symbol: String, suggestion: String?): JsonObject =
        buildJsonObject {
            put("severity", severity)
            put("kind", kind)
            put("message", message)
            put("symbolFqName", symbol)
            suggestion?.let { put("suggestion", it) }
        }

    private fun node(
        name: String, kind: String, rule: String, detail: String, attributes: Map<String, String> = emptyMap(),
    ): JsonObject = buildJsonObject {
        put("fqName", name)
        put("simpleName", name.substringAfterLast('.').substringAfterLast('#'))
        put("packageName", name.substringBefore('#').substringBeforeLast('.', ""))
        put("kind", kind)
        put("discoveryRule", rule)
        put("discoveryExplanation", detail)
        put("attributes", JsonObject(attributes.mapValues { JsonPrimitive(it.value) }))
    }
}
