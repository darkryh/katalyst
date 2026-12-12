package io.github.darkryh.katalyst.aot

import io.github.darkryh.katalyst.discovery.model.MemberSection
import io.github.darkryh.katalyst.discovery.model.PlanComponent
import io.github.darkryh.katalyst.discovery.model.PlanData
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import io.github.darkryh.katalyst.discovery.model.SchedulerSection
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import java.io.File

/** Only retain annotation hits. Never keep a class tree for every class in a dependency. */
internal fun serializableNames(entry: File, javaVersion: Int): List<String> =
    ClassFiles(emptyList(), listOf(entry), javaVersion).use { files ->
        files.names(entry) { true }.filter { name ->
            var annotated = false
            ClassReader(checkNotNull(files.bytes(name))).accept(object : ClassVisitor(Opcodes.ASM9) {
                override fun visitAnnotation(descriptor: String, visible: Boolean): Nothing? {
                    if (descriptor == SERIALIZABLE) annotated = true
                    return null
                }
            }, ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
            annotated
        }.toList()
    }

private const val SERIALIZABLE = "Lkotlinx/serialization/Serializable;"
private const val LOADER = "io.github.darkryh.katalyst.di.aot.LoadedPlan"

internal class NativeReflection(private val files: ClassFiles) {
    private class Access {
        val fields = sortedSetOf<String>()
        val methods = linkedSetOf<Pair<String, List<String>>>()
    }

    private val types = linkedMapOf<Pair<String, String>, Access>()
    private fun type(name: String, condition: String = LOADER): Access =
        types.getOrPut(condition to name) { Access() }

    private fun method(owner: String, name: String, descriptor: String) {
        type(owner).methods += name to Type.getArgumentTypes(descriptor).map { it.className }
    }

    /** Registers what stays reflective. Generated code names everything else directly, so it needs no metadata. */
    fun plan(plan: PlanData) {
        type(PlanFormat.CALL_SITES).methods += "<init>" to emptyList<String>()
        if (plan.configBinders.any { it != PlanFormat.NO_CALL_SITE }) {
            type(PlanFormat.CONFIG_BINDERS).methods += "<init>" to emptyList<String>()
        }
        plan.components.filter { it.factory == PlanFormat.NO_CALL_SITE }.forEach(::constructor)
        for ((table, site) in plan.tables.zip(plan.tableSites)) {
            if (site != PlanFormat.NO_CALL_SITE) continue
            val access = type(table)
            // The runtime probes INSTANCE on every table it has to reflect on.
            access.fields += "INSTANCE"
            if (files.facts(table)!!.fields.none { it.name == "INSTANCE" }) {
                if (table in plan.schemaOnlyTables) {
                    type(table.substringBeforeLast('$')).fields += table.substringAfterLast('$')
                } else access.methods += "<init>" to emptyList<String>()
            }
        }
        val members = MemberSection(plan)
        for ((key, route) in members.exactRoutes) {
            val (owner, name, descriptor) = key
            method(owner, name, descriptor)
            route.defaults?.let { method(owner, "$name\$default", it) }
            route.parameters.forEach { argument(it.type) }
        }
        for (property in members.properties.values.flatten()) {
            if (property.readSite == PlanFormat.NO_CALL_SITE) {
                property.getter?.let { type(property.owner).methods += it to emptyList<String>() }
                    ?: type(property.owner).fields.add(checkNotNull(property.field))
            }
            if (property.writeSite == PlanFormat.NO_CALL_SITE) {
                property.setter?.let { type(property.owner).methods += it to listOf(property.type) }
                    ?: type(property.owner).fields.add(checkNotNull(property.field))
            }
        }
        plan.sections[SchedulerSection.ID]?.let { bytes ->
            SchedulerSection.decode(bytes).sitesClass?.let { type(it).methods += "<init>" to emptyList<String>() }
        }
    }

    /** A value class arrives boxed and is unwrapped before an exact call. */
    private fun argument(name: String) {
        if (files.facts(name)?.methods?.any { it.name == "unbox-impl" } == true) {
            type(name).methods += "unbox-impl" to emptyList<String>()
        }
    }

    private fun constructor(component: PlanComponent) {
        val descriptor = component.constructorDescriptor ?: return
        val owner = component.name
        val args = component.dependencies.filterNot { it.property }
        args.forEach { argument(it.type) }
        val result = Type.getReturnType(descriptor)
        val value = result != Type.VOID_TYPE
        method(owner, if (value) "constructor-impl" else "<init>", descriptor)
        if (value) method(owner, "box-impl", "(${result.descriptor})L${owner.internalName()};")
        if (args.any { it.optional }) {
            val params = Type.getArgumentTypes(descriptor).take(args.size).joinToString("") { it.descriptor }
            val masks = "I".repeat((args.size + 31) / 32)
            method(owner, if (value) "constructor-impl\$default" else "<init>",
                "($params${masks}Lkotlin/jvm/internal/DefaultConstructorMarker;)${result.descriptor}")
        }
    }

    fun serializer(name: String) {
        val node = files.facts(name) ?: return
        if (node.visibleAnnotations.orEmpty().none { it.desc == SERIALIZABLE }) return
        val companion = node.fields.firstOrNull { it.name == "Companion" }
        val owner = companion?.let { Type.getType(it.desc).className } ?: name
        val methods = files.facts(owner)?.methods.orEmpty()
        if (methods.none { it.name == "serializer" && it.desc == "()Lkotlinx/serialization/KSerializer;" }) return
        val condition = "kotlinx.serialization.internal.PlatformKt"
        val access = type(name, condition)
        access.fields += "Companion"
        if (companion == null) access.fields += "INSTANCE"
        type(owner, condition).methods += "serializer" to emptyList<String>()
    }

    fun json(): String = buildJsonObject {
        put("reflection", JsonArray(types.map { (key, access) ->
            buildJsonObject {
                put("condition", buildJsonObject { put("typeReached", key.first) })
                put("type", key.second)
                if (access.fields.isNotEmpty()) put("fields", JsonArray(access.fields.map { field ->
                    buildJsonObject { put("name", field) }
                }))
                if (access.methods.isNotEmpty()) put("methods", JsonArray(access.methods.map { (method, args) ->
                    buildJsonObject {
                        put("name", method)
                        put("parameterTypes", JsonArray(args.map(::JsonPrimitive)))
                    }
                }))
            }
        }))
    }.toString()
}
