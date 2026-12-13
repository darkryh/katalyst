package io.github.darkryh.katalyst.aot

import io.github.darkryh.katalyst.aot.spi.KotlinFacts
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
import kotlin.metadata.KmClass
import kotlin.metadata.isDelegated
import kotlin.metadata.isSecondary
import kotlin.metadata.isVar
import kotlin.metadata.jvm.JvmMethodSignature
import kotlin.metadata.jvm.KotlinClassMetadata
import kotlin.metadata.jvm.fieldSignature
import kotlin.metadata.jvm.getterSignature
import kotlin.metadata.jvm.setterSignature
import kotlin.metadata.jvm.signature

/**
 * Facts from one classpath entry that decide what its libraries reflect on. One line per fact, so that they can be cached.
 * A name alone is a `@Serializable` class. A name and a parent is a class hierarchy edge.
 */
internal fun nativeIndex(entry: File, javaVersion: Int): List<String> =
    ClassFiles(emptyList(), listOf(entry), javaVersion).use { files ->
        files.names(entry) { true }.flatMap { name ->
            val reader = ClassReader(checkNotNull(files.bytes(name)))
            var annotated = false
            reader.accept(object : ClassVisitor(Opcodes.ASM9) {
                override fun visitAnnotation(descriptor: String, visible: Boolean): Nothing? {
                    if (descriptor == SERIALIZABLE) annotated = true
                    return null
                }
            }, ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
            val parent = reader.interfaces.firstOrNull { it.binaryName() in ROOTS }
                ?: reader.superName?.takeUnless { it.startsWith("java/") || it.startsWith("kotlin/") }
            listOfNotNull(name.takeIf { annotated }, parent?.let { "$name ${it.binaryName()}" })
        }.toList()
    }

private const val SERIALIZABLE = "Lkotlinx/serialization/Serializable;"
private const val COLUMN_TYPE = "org.jetbrains.exposed.v1.core.IColumnType"
private const val ENTITY = "org.jetbrains.exposed.v1.dao.Entity"
private const val ENTITY_CLASS = "org.jetbrains.exposed.v1.dao.EntityClass"
private const val CHANNEL_HANDLER = "io.netty.channel.ChannelHandler"

/** The interfaces that start a hierarchy of interest. Other interfaces are not indexed. */
private val ROOTS = setOf(COLUMN_TYPE, CHANNEL_HANDLER, "io.netty.channel.ChannelInboundHandler", "io.netty.channel.ChannelOutboundHandler")
private const val LOADER = "io.github.darkryh.katalyst.di.aot.LoadedPlan"

internal class NativeReflection(private val files: ClassFiles) {
    class Access {
        val fields = sortedSetOf<String>()
        val methods = linkedSetOf<Pair<String, List<String>>>()
    }

    private val types = linkedMapOf<Pair<String, String>, Access>()
    private val resources = linkedSetOf<Pair<String, String>>()

    fun type(name: String, condition: String = LOADER): Access =
        types.getOrPut(condition to name) { Access() }

    fun resource(path: String, condition: String) {
        resources += condition to path
    }

    fun method(owner: String, name: String, descriptor: String, condition: String = LOADER) {
        type(owner, condition).methods += name to Type.getArgumentTypes(descriptor).map { it.className }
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

    /** Registers what kotlinx.serialization, Exposed and Netty look up in the classes of the [index]. */
    fun libraries(index: List<String>) {
        val (edges, serializable) = index.partition { ' ' in it }
        serializable.forEach(::serializer)
        val children = edges.groupBy({ it.substringAfter(' ') }, { it.substringBefore(' ') })
        fun descendants(root: String) = generateSequence(listOf(root)) { level ->
            level.flatMap { children[it].orEmpty() }.ifEmpty { null }
        }.flatten().drop(1).distinct().toList()
        descendants(COLUMN_TYPE).forEach(::columnType)
        val entities = descendants(ENTITY)
        // Kotlin also looks at the fields of the base class when it lists the properties of an entity.
        if (entities.isNotEmpty()) type(ENTITY, ENTITY_CLASS)
        entities.forEach(::entity)
        // Netty looks for a skip annotation on the event methods of each handler. Its own metadata for this has no effect
        // in an image built with exact metadata.
        descendants(CHANNEL_HANDLER).forEach { type(it, it) }
    }

    private fun serializer(name: String) {
        val node = files.facts(name) ?: return
        if (node.visibleAnnotations.orEmpty().none { it.desc == SERIALIZABLE }) return
        val companion = kotlin(name)?.companionObject?.let { field -> node.fields.firstOrNull { it.name == field } }
        val owner = companion?.let { Type.getType(it.desc).className } ?: name
        // One overload without parameters, or one that takes the serializer of every type argument.
        val serializers = files.facts(owner)?.methods.orEmpty().filter {
            it.name == "serializer" && Type.getReturnType(it.desc).className == "kotlinx.serialization.KSerializer"
        }
        if (serializers.isEmpty()) return
        val condition = "kotlinx.serialization.internal.PlatformKt"
        // The lookup always tries the default companion name first.
        type(name, condition).fields += listOf("Companion", companion?.name ?: "INSTANCE")
        serializers.forEach { serializer ->
            method(owner, serializer.name, serializer.desc, condition)
        }
    }

    /**
     * Exposed copies the column type of every foreign key: it reads each mutable property and each property named like
     * a constructor parameter, also inherited ones, and calls the primary constructor.
     */
    private fun columnType(name: String) {
        val kotlin = kotlin(name) ?: return
        // Kotlin looks for an inherited member in the class itself first, so that query must be possible for each type.
        type(name, name)
        val constructor = kotlin.constructors.firstOrNull { !it.isSecondary }
        if (files.facts(name)!!.access and Opcodes.ACC_ABSTRACT == 0) {
            constructor?.signature?.let { member(name, it) }
        }
        val parameters = constructor?.valueParameters.orEmpty().map { it.name }
        for (owner in listOf(name) + files.ancestors(name)) {
            for (property in kotlin(owner)?.properties.orEmpty()) {
                if (!property.isVar && property.name !in parameters) continue
                property.getterSignature?.let { accessor(owner, it) }
                property.setterSignature?.let { accessor(owner, it) }
            }
        }
    }

    /** Exposed calls the primary constructor of an entity, and reads the property delegates when it loads relations. */
    private fun entity(name: String) {
        val kotlin = kotlin(name) ?: return
        kotlin.constructors.firstOrNull { !it.isSecondary }?.signature?.let { member(name, it, ENTITY_CLASS) }
        for (property in kotlin.properties.filter { it.isDelegated }) {
            property.fieldSignature?.let { type(name, ENTITY_CLASS).fields += it.name }
        }
    }

    private fun kotlin(name: String): KmClass? =
        files.facts(name)?.let { (KotlinFacts.readMetadata(it) as? KotlinClassMetadata.Class)?.kmClass }

    private fun accessor(owner: String, signature: JvmMethodSignature) {
        val method = files.facts(owner)!!.methods.firstOrNull { it.name == signature.name && it.desc == signature.descriptor }
        // Kotlin refuses to read a private property, so Exposed cannot copy such a type on the JVM either.
        val unused = Opcodes.ACC_PRIVATE or Opcodes.ACC_ABSTRACT
        if (method != null && method.access and unused == 0) member(owner, signature)
    }

    private fun member(owner: String, signature: JvmMethodSignature, condition: String = owner) =
        method(owner, signature.name, signature.descriptor, condition)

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
        if (resources.isNotEmpty()) put("resources", JsonArray(resources.map { (condition, path) ->
            buildJsonObject {
                put("condition", buildJsonObject { put("typeReached", condition) })
                put("glob", path)
            }
        }))
    }.toString()
}
