package io.github.darkryh.katalyst.aot

import io.github.darkryh.katalyst.aot.spi.KotlinFacts
import io.github.darkryh.katalyst.aot.spi.internalName
import io.github.darkryh.katalyst.conventions.KatalystConventions as Names
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes.*
import org.objectweb.asm.Type
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.MethodNode
import java.io.File
import kotlin.metadata.KmClassifier
import kotlin.metadata.KmType
import kotlin.metadata.declaresDefaultValue
import kotlin.metadata.isInner
import kotlin.metadata.isNullable
import kotlin.metadata.isSecondary
import kotlin.metadata.jvm.KotlinClassMetadata
import kotlin.metadata.jvm.signature

private const val MARKER = "Lkotlin/jvm/internal/DefaultConstructorMarker;"
private const val CONFIG_AOT = "io/github/darkryh/katalyst/config/provider/ConfigAot"
private const val PROVIDER = "Lio/github/darkryh/katalyst/core/config/ConfigProvider;"
private const val CONFIG_PROVIDER = "io/github/darkryh/katalyst/core/config/ConfigProvider"
private const val CONFIG_KEY = "Lio/github/darkryh/katalyst/config/provider/ConfigKey;"
private const val CONFIG_PREFIX_DESC = "Lio/github/darkryh/katalyst/config/provider/ConfigPrefix;"
private const val OBJECT = "Ljava/lang/Object;"
private const val DURATION = "kotlin/time/Duration"

/**
 * Build-time equivalent of `ConfigBinder.bind` / `bindBinding`. A type is bound by generated code only when every
 * decision `ConfigBinder` makes reflectively (primary constructor, key of each parameter, supported type, optional and
 * nullable handling) can be made from the class file and the constructor is callable from generated code; anything
 * else is left to `ConfigBinder` at boot (same behaviour, same messages), reported as the type's fallback.
 */
internal class ConfigBinders(private val files: ClassFiles) {
    enum class Kind { STRING, INT, LONG, BOOLEAN, DOUBLE, FLOAT, DURATION, LIST, ENUM }

    class Parameter(
        val kind: Kind, val key: String, val name: String, val optional: Boolean, val nullable: Boolean,
        val jvm: Type, val enumClass: String?,
    )

    sealed interface Plan {
        val owner: String
        val typeName: String

        class Binding(override val owner: String, override val typeName: String) : Plan
        class Prefixed(
            override val owner: String, override val typeName: String, val descriptor: String, val defaults: String?,
            val marker: Boolean, val parameters: List<Parameter>, val valueClass: Boolean,
        ) : Plan
    }

    /** Requires a linked binder and attributes any rejected shape to its member. */
    fun requirePlan(owner: ClassNode): Plan {
        val (plan, rejection) = plan(owner)
        if (plan != null) return plan
        val kotlin = (KotlinFacts.readMetadata(owner) as? KotlinClassMetadata.Class)?.kmClass
        val member = kotlin?.constructors?.firstOrNull { !it.isSecondary }?.signature
        val type = owner.name.replace('/', '.')
        error("Cannot link configuration $type.${member ?: "<init>"}: $rejection")
    }

    /** The generated binder for [owner], or the binding error for an unsupported shape. */
    fun plan(owner: ClassNode): Pair<Plan?, String?> {
        val typeName = owner.innerClasses.firstOrNull { it.name == owner.name }?.innerName ?: owner.name.substringAfterLast('/')
        val isBinding = Names.CONFIG_BINDING in files.ancestors(owner.name.replace('/', '.'))
        val bindingError = "ConfigBinding $typeName must declare a primary constructor taking a single ConfigProvider"
        val kotlin = (KotlinFacts.readMetadata(owner) as? KotlinClassMetadata.Class)?.kmClass
        val primary = kotlin?.constructors?.firstOrNull { !it.isSecondary }
            ?: return null to if (isBinding) "$bindingError (ConfigBinding without a single ConfigProvider constructor)"
                else "Config type $typeName has no primary constructor"
        val signature = primary.signature ?: return null to "no JVM signature"
        val descriptor = signature.descriptor
        val method = owner.methods.singleOrNull { it.name == signature.name && it.desc == descriptor }
            ?: return null to "constructor not found"
        if (kotlin.isInner) return null to if (isBinding) bindingError else "inner class requires an outer receiver"
        if (owner.access and ACC_PUBLIC == 0) return null to inaccessible(owner, method.access, "non-public class")
        if (method.access and ACC_PUBLIC == 0) return null to inaccessible(owner, method.access, "non-public constructor")
        val valueClass = signature.name == "constructor-impl"

        if (isBinding) {
            val single = primary.valueParameters.singleOrNull()
            val provider = (single?.type?.classifier as? KmClassifier.Class)?.name == CONFIG_PROVIDER
            return if (provider && descriptor == "($PROVIDER)V") Plan.Binding(owner.name, typeName) to null
            else null to "$bindingError (ConfigBinding without a single ConfigProvider constructor)"
        }

        val prefix = owner.visibleAnnotations.orEmpty().firstOrNull { it.desc == CONFIG_PREFIX_DESC }
            ?.values?.getOrNull(1) as? String
        val jvmArguments = Type.getArgumentTypes(descriptor)
        val marker = jvmArguments.lastOrNull()?.descriptor == MARKER
        val jvmParameters = if (marker) jvmArguments.dropLast(1) else jvmArguments.toList()
        if (jvmParameters.size != primary.valueParameters.size) return null to "constructor parameter adaptation"
        val parameters = primary.valueParameters.mapIndexed { index, parameter ->
            val key = annotatedKey(method, index) ?: prefix?.let { "$it.${kebab(parameter.name)}" }
                ?: return null to "Config parameter $typeName.${parameter.name} needs @ConfigKey or class @ConfigPrefix " +
                    "(neither @ConfigKey nor @ConfigPrefix)"
            val (kind, enumClass) = kind(parameter.type) ?: return null to unsupportedType(typeName, parameter.name, key, parameter.type)
            Parameter(kind, key, parameter.name, parameter.declaresDefaultValue, parameter.type.isNullable,
                jvmParameters[index], enumClass)
        }
        val optional = parameters.any { it.optional }
        var defaults: String? = null
        if (optional) {
            val base = jvmParameters.joinToString(separator = "", prefix = "(") { it.descriptor }
            val suffix = if (valueClass) "Ljava/lang/Object;" else MARKER
            val defaultsName = if (valueClass) "constructor-impl\$default" else "<init>"
            defaults = base + "I".repeat((parameters.size + 31) / 32) + suffix + ")" + Type.getReturnType(descriptor).descriptor
            if (owner.methods.none { it.name == defaultsName && it.desc == defaults && it.access and ACC_PUBLIC != 0 }) {
                return null to "defaults constructor not found"
            }
        }
        return Plan.Prefixed(owner.name, typeName, descriptor, defaults, marker, parameters, valueClass) to null
    }

    private fun inaccessible(owner: ClassNode, access: Int, reason: String): String {
        val modifiers = java.lang.reflect.Modifier.toString(access and (ACC_PUBLIC or ACC_PROTECTED or ACC_PRIVATE))
        val visibility = if (modifiers.isEmpty()) "with package access" else "with modifiers \"$modifiers\""
        return "java.lang.IllegalAccessException: class kotlin.reflect.jvm.internal.calls.CallerImpl\$Constructor " +
            "cannot access a member of class ${owner.name.replace('/', '.')} $visibility ($reason)"
    }

    private fun unsupportedType(typeName: String, parameter: String, key: String, type: KmType): String {
        val classifier = (type.classifier as? KmClassifier.Class)?.name
        val reason = if (classifier in listOf("kotlin/collections/List", "kotlin/collections/MutableList")) {
            "Only List<String> is supported for '$key'"
        } else {
            val name = classifier?.substringAfterLast('/')?.substringAfterLast('.') ?: type.classifier
            "Unsupported configuration type '$name' for $typeName.$parameter"
        }
        return "$reason (unsupported parameter type)"
    }

    private fun annotatedKey(method: MethodNode, index: Int): String? =
        method.visibleParameterAnnotations?.getOrNull(index)?.firstOrNull { it.desc == CONFIG_KEY }
            ?.values?.getOrNull(1) as? String

    private fun kind(type: KmType): Pair<Kind, String?>? {
        val classifier = type.classifier as? KmClassifier.Class ?: return null
        return when (classifier.name) {
            "kotlin/String" -> Kind.STRING to null
            "kotlin/Int" -> Kind.INT to null
            "kotlin/Long" -> Kind.LONG to null
            "kotlin/Boolean" -> Kind.BOOLEAN to null
            "kotlin/Double" -> Kind.DOUBLE to null
            "kotlin/Float" -> Kind.FLOAT to null
            DURATION -> Kind.DURATION to null
            "kotlin/collections/List", "kotlin/collections/MutableList" -> {
                val element = type.arguments.singleOrNull()?.type?.classifier as? KmClassifier.Class
                if (element?.name == "kotlin/String") Kind.LIST to null else null
            }
            else -> {
                val binary = classifier.name.replace('.', '$').replace('/', '.')
                val node = files.facts(binary)
                if (node != null && node.access and ACC_ENUM != 0) Kind.ENUM to node.name else null
            }
        }
    }

    private val acronymBoundary = Regex("([A-Z]+)([A-Z][a-z])")
    private val upperBoundary = Regex("([a-z0-9])([A-Z])")

    /** Same camelCase to kebab-case rule as `ConfigKeyNames.kebab`, which a test keeps in step. */
    internal fun kebab(name: String): String =
        name.replace(acronymBoundary, "$1-$2").replace(upperBoundary, "$1-$2").lowercase()
}

/** Writes [PlanFormat.CONFIG_BINDERS]: one private static method per bound type behind a `tableswitch`. */
internal class ConfigBinderEmitter(private val output: File) {
    private val plans = mutableListOf<ConfigBinders.Plan>()

    fun add(plan: ConfigBinders.Plan): Int = plans.size.also { plans += plan }

    fun finish() {
        if (plans.isEmpty()) return
        val name = PlanFormat.CONFIG_BINDERS.internalName()
        val writer = object : ClassWriter(COMPUTE_FRAMES or COMPUTE_MAXS) {
            override fun getCommonSuperClass(type1: String, type2: String): String = "java/lang/Object"
        }
        writer.visit(V21, ACC_PUBLIC or ACC_FINAL or ACC_SUPER, name, null, "java/lang/Object",
            arrayOf("$DI_AOT/AotConfigBinders"))
        writer.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null).apply {
            visitCode()
            visitVarInsn(ALOAD, 0)
            visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
            visitInsn(RETURN)
            visitMaxs(0, 0)
            visitEnd()
        }
        plans.forEachIndexed { index, plan ->
            writer.visitMethod(ACC_PRIVATE or ACC_STATIC, "b$index", "($PROVIDER)$OBJECT", null, null).apply {
                visitCode()
                when (plan) {
                    is ConfigBinders.Plan.Binding -> binding(plan)
                    is ConfigBinders.Plan.Prefixed -> prefixed(plan)
                }
                visitMaxs(0, 0)
                visitEnd()
            }
        }
        writer.visitMethod(ACC_PUBLIC, "bind", "(I$PROVIDER)$OBJECT", null, null).apply {
            visitCode()
            val fallback = Label()
            val cases = Array(plans.size) { Label() }
            visitVarInsn(ILOAD, 1)
            visitTableSwitchInsn(0, plans.size - 1, fallback, *cases)
            cases.forEachIndexed { index, label ->
                visitLabel(label)
                visitVarInsn(ALOAD, 2)
                visitMethodInsn(INVOKESTATIC, name, "b$index", "($PROVIDER)$OBJECT", false)
                visitInsn(ARETURN)
            }
            visitLabel(fallback)
            visitTypeInsn(NEW, "java/lang/IllegalStateException")
            visitInsn(DUP)
            visitMethodInsn(INVOKESPECIAL, "java/lang/IllegalStateException", "<init>", "()V", false)
            visitInsn(ATHROW)
            visitMaxs(0, 0)
            visitEnd()
        }
        writer.visitEnd()
        output.resolve("$name.class").apply {
            parentFile.mkdirs()
            writeBytes(writer.toByteArray())
        }
    }

    private fun MethodVisitor.binding(plan: ConfigBinders.Plan.Binding) {
        val start = Label()
        val end = Label()
        val handler = Label()
        visitTryCatchBlock(start, end, handler, "java/lang/Throwable")
        visitLabel(start)
        visitTypeInsn(NEW, plan.owner)
        visitInsn(DUP)
        visitVarInsn(ALOAD, 0)
        visitMethodInsn(INVOKESPECIAL, plan.owner, "<init>", "($PROVIDER)V", false)
        visitLabel(end)
        visitInsn(ARETURN)
        visitLabel(handler)
        // ConfigBinder calls the constructor through reflection, which wraps whatever it throws.
        visitMethodInsn(INVOKESTATIC, CONFIG_AOT, "bindingFailure", "(Ljava/lang/Throwable;)Ljava/lang/Exception;", false)
        visitInsn(ATHROW)
    }

    private fun MethodVisitor.prefixed(plan: ConfigBinders.Plan.Prefixed) {
        val parameters = plan.parameters
        parameters.forEachIndexed { index, parameter ->
            visitVarInsn(ALOAD, 0)
            visitLdcInsn(parameter.key)
            visitLdcInsn(plan.typeName)
            visitLdcInsn(parameter.name)
            visitInsn(if (parameter.optional) ICONST_1 else ICONST_0)
            visitInsn(if (parameter.nullable) ICONST_1 else ICONST_0)
            visitMethodInsn(INVOKESTATIC, CONFIG_AOT, "read",
                "(${PROVIDER}Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;ZZ)$OBJECT", false)
            convert(parameter)
            visitVarInsn(ASTORE, index + 1)
        }
        val start = Label()
        val end = Label()
        val handler = Label()
        visitTryCatchBlock(start, end, handler, "java/lang/Throwable")
        visitLabel(start)
        if (!plan.valueClass) {
            visitTypeInsn(NEW, plan.owner)
            visitInsn(DUP)
        }
        parameters.forEachIndexed { index, parameter ->
            visitVarInsn(ALOAD, index + 1)
            load(parameter)
        }
        if (plan.defaults == null) {
            if (plan.marker) visitInsn(ACONST_NULL)
            invokePrefixedConstructor(plan, plan.descriptor, defaulted = false)
        } else {
            for (mask in 0 until (parameters.size + 31) / 32) {
                visitInsn(ICONST_0)
                parameters.forEachIndexed { index, parameter ->
                    if (parameter.optional && index / 32 == mask) {
                        visitVarInsn(ALOAD, index + 1)
                        visitLdcInsn(1 shl (index % 32))
                        visitMethodInsn(INVOKESTATIC, CONFIG_AOT, "skipBit", "(${OBJECT}I)I", false)
                        visitInsn(IOR)
                    }
                }
            }
            visitInsn(ACONST_NULL)
            invokePrefixedConstructor(plan, plan.defaults, defaulted = true)
        }
        visitLabel(end)
        visitInsn(ARETURN)
        visitLabel(handler)
        visitVarInsn(ASTORE, parameters.size + 1)
        visitLdcInsn(plan.typeName)
        visitVarInsn(ALOAD, parameters.size + 1)
        visitMethodInsn(INVOKESTATIC, CONFIG_AOT, "invalid",
            "(Ljava/lang/String;Ljava/lang/Throwable;)Lio/github/darkryh/katalyst/core/config/ConfigException;", false)
        visitInsn(ATHROW)
    }

    private fun MethodVisitor.invokePrefixedConstructor(plan: ConfigBinders.Plan.Prefixed, descriptor: String, defaulted: Boolean) {
        if (plan.valueClass) {
            visitMethodInsn(INVOKESTATIC, plan.owner, if (defaulted) "constructor-impl\$default" else "constructor-impl", descriptor, false)
            visitMethodInsn(INVOKESTATIC, plan.owner, "box-impl", "(${Type.getReturnType(descriptor).descriptor})L${plan.owner};", false)
        } else {
            visitMethodInsn(INVOKESPECIAL, plan.owner, "<init>", descriptor, false)
        }
    }

    /** Stack: raw value. Leaves the converted value (or the raw marker) as an object. */
    private fun MethodVisitor.convert(parameter: ConfigBinders.Parameter) {
        val helper = when (parameter.kind) {
            ConfigBinders.Kind.STRING -> {
                visitMethodInsn(INVOKESTATIC, CONFIG_AOT, "string", "($OBJECT)$OBJECT", false)
                return
            }
            ConfigBinders.Kind.INT -> "int"
            ConfigBinders.Kind.LONG -> "long"
            ConfigBinders.Kind.BOOLEAN -> "boolean"
            ConfigBinders.Kind.DOUBLE -> "double"
            ConfigBinders.Kind.FLOAT -> "float"
            ConfigBinders.Kind.DURATION -> "duration"
            ConfigBinders.Kind.LIST -> "stringList"
            ConfigBinders.Kind.ENUM -> "enum"
        }
        visitLdcInsn(parameter.key)
        if (parameter.kind == ConfigBinders.Kind.ENUM) {
            visitLdcInsn(Type.getObjectType(parameter.enumClass!!))
            visitMethodInsn(INVOKESTATIC, CONFIG_AOT, helper, "(${OBJECT}Ljava/lang/String;Ljava/lang/Class;)$OBJECT", false)
        } else {
            visitMethodInsn(INVOKESTATIC, CONFIG_AOT, helper, "(${OBJECT}Ljava/lang/String;)$OBJECT", false)
        }
    }

    /** Stack: the stored object. Leaves it as the constructor's parameter type. */
    private fun MethodVisitor.load(parameter: ConfigBinders.Parameter) {
        val type = parameter.jvm
        when {
            type.sort == Type.LONG && parameter.kind == ConfigBinders.Kind.DURATION -> {
                visitMethodInsn(INVOKESTATIC, CONFIG_AOT, "durationOrZero", "($OBJECT)$OBJECT", false)
                visitTypeInsn(CHECKCAST, DURATION)
                visitMethodInsn(INVOKEVIRTUAL, DURATION, "unbox-impl", "()J", false)
            }
            type.sort in Type.BOOLEAN..Type.DOUBLE -> {
                val name = when (type.sort) {
                    Type.BOOLEAN -> "unBoolean"
                    Type.INT -> "unInt"
                    Type.LONG -> "unLong"
                    Type.DOUBLE -> "unDouble"
                    Type.FLOAT -> "unFloat"
                    else -> error("unsupported primitive config parameter ${type.descriptor}")
                }
                visitMethodInsn(INVOKESTATIC, CONFIG_AOT, name, "($OBJECT)${type.descriptor}", false)
            }
            else -> {
                if (parameter.optional) visitMethodInsn(INVOKESTATIC, CONFIG_AOT, "unskip", "($OBJECT)$OBJECT", false)
                visitTypeInsn(CHECKCAST, type.internalName)
            }
        }
    }
}
