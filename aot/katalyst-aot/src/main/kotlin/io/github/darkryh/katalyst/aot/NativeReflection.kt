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
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.MethodInsnNode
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
        val signature = Type.getMethodType(descriptor)
        type(owner).methods += name to signature.argumentTypes.map { it.className }
        for (arg in signature.argumentTypes + signature.returnType) {
            if (arg.sort == Type.OBJECT) type(arg.className)
            if (arg.sort == Type.ARRAY && arg.elementType.sort == Type.OBJECT) type(arg.elementType.className)
        }
    }

    fun plan(plan: PlanData, generated: Set<String>) {
        type(PlanFormat.CALL_SITES).methods += "<init>" to emptyList<String>()
        if (plan.configBinders.any { it != PlanFormat.NO_CALL_SITE }) {
            type(PlanFormat.CONFIG_BINDERS).methods += "<init>" to emptyList<String>()
        }
        plan.configs.forEach { type(it) }
        for (component in plan.components) {
            type(component.name)
            (component.aliases + component.analyzerAliases).forEach { type(it) }
            component.dependencies.forEach { type(it.type) }
            if (component.factory == PlanFormat.NO_CALL_SITE) constructor(component)
        }
        for (table in plan.tables) {
            val access = type(table)
            // isKotlinObject also probes INSTANCE on non-singletons.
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
            val access = type(property.owner)
            type(property.type)
            property.getter?.let { access.methods += it to emptyList<String>() }
            property.setter?.let { access.methods += it to listOf(property.type) }
            if (property.getter == null || property.setter == null) access.fields += checkNotNull(property.field)
        }
        plan.sections[SchedulerSection.ID]?.let { bytes ->
            SchedulerSection.decode(bytes).sitesClass?.let { sites ->
                type(sites).methods += "<init>" to emptyList<String>()
                generated.filter { it.startsWith("$sites\$Shard") }.forEach(::schedulerCalls)
            }
        }
    }

    private fun argument(name: String) {
        val access = type(name)
        if (files.facts(name)?.methods?.any { it.name == "unbox-impl" } == true) {
            access.methods += "unbox-impl" to emptyList<String>()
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
            val marker = if (value) "java/lang/Object" else "kotlin/jvm/internal/DefaultConstructorMarker"
            method(owner, if (value) "constructor-impl\$default" else "<init>", "($params${masks}L$marker;)${result.descriptor}")
        }
    }

    /** Read the actual indirect targets, including default bridges, from the verified scheduler shards. */
    private fun schedulerCalls(name: String) {
        val node = ClassNode()
        ClassReader(checkNotNull(files.bytes(name))).accept(node, ClassReader.SKIP_FRAMES)
        for (site in node.methods) {
            val strings = mutableListOf<String>()
            for (insn in site.instructions) {
                if (insn is LdcInsnNode && insn.cst is String) strings += insn.cst as String
                if (insn !is MethodInsnNode || !insn.owner.endsWith("/SchedulerCallAccess")) continue
                when (insn.name) {
                    "parameterType" -> type(strings.last())
                    "unbox" -> argument(strings[strings.size - 2])
                    "invokeMember" -> {
                        val index = strings.indexOfLast { it.startsWith("(") }
                        method(strings[index - 2], strings[index - 1], strings[index])
                    }
                }
            }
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
