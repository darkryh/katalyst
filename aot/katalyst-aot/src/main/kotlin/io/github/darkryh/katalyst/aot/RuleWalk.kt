package io.github.darkryh.katalyst.aot

import org.objectweb.asm.Opcodes.*
import org.objectweb.asm.Type
import org.objectweb.asm.signature.SignatureReader
import org.objectweb.asm.signature.SignatureVisitor
import org.objectweb.asm.tree.AnnotationNode
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.MethodNode
import kotlin.metadata.*
import kotlin.metadata.jvm.*

/** One work queue per rule so a second path with different access never inherits the first path's policy. */
internal class RuleWalk(val engine: ReflectionRules, val rule: NativeRule, private val id: Int) {
    val types = hashSetOf<String>()
    val members = hashSetOf<String>()
    private val pending = ArrayDeque<ClassNode>()
    private val seenModels = hashSetOf<String>()
    private val seenAnnotations = hashSetOf<String>()

    fun node(name: String, why: String) = engine.node(name, "[$id] $why")

    fun register(name: String, why: String): NativeReflection.Access {
        types.add(name)
        return engine.register(name, "[$id] $why")
    }

    /** A member does not add a reason to a type that this rule already explained. */
    private fun access(owner: String, why: String) =
        if (owner in types) engine.entry(owner) else register(owner, why)

    fun method(owner: String, m: MethodNode, why: String) {
        members.add("$owner.${m.name}${m.desc}")
        access(owner, why).methods += m.name to Type.getArgumentTypes(m.desc).map { it.className }
    }

    private fun field(owner: String, name: String, why: String) {
        members.add("$owner.$name")
        access(owner, why).fields += name
    }

    fun fields(selection: Set<String>?): Int {
        val annotation = rule.annotation
        val owners = if (annotation == null) selection.orEmpty() else engine.candidates(annotation, true)
        var matched = 0
        for (owner in owners) {
            if (selection != null && owner !in selection) continue
            val c = node(owner, "selected field") ?: continue
            for (f in c.fields) {
                val markers = f.visibleAnnotations.orEmpty() + f.invisibleAnnotations.orEmpty()
                if (f.name != rule.member && markers.none { Type.getType(it.desc).className == annotation }) continue
                field(owner, f.name, "field ${f.name}")
                matched++
            }
        }
        return matched
    }

    fun constructors(name: String) {
        val c = node(name, "constructors") ?: return
        register(name, "selected")
        for (m in c.methods) if (m.name == "<init>") method(name, m, "selected")
    }

    fun annotations(values: List<AnnotationNode>?, why: String) {
        for (a in values.orEmpty()) {
            val name = Type.getType(a.desc).className
            val c = engine.annotation(name, "[$id] annotation on $why") ?: continue
            register(name, "annotation on $why")
            if (!seenAnnotations.add(name)) continue
            for (m in c.methods) if (m.access and ACC_ABSTRACT != 0) {
                method(name, m, "annotation accessor")
                val type = Type.getReturnType(m.desc)
                val element = if (type.sort == Type.ARRAY) type.elementType else type
                if (element.sort == Type.OBJECT && element.className != "java.lang.String" && element.className != "java.lang.Class") {
                    val nested = node(element.className, "$name.${m.name}") ?: continue
                    if (nested.access and ACC_ANNOTATION != 0) annotations(listOf(AnnotationNode(element.descriptor)), name)
                    else register(element.className, "$name.${m.name}")
                }
            }
        }
    }

    fun annotations(m: MethodNode, why: String) {
        annotations(m.visibleAnnotations, why)
        m.visibleParameterAnnotations?.forEach { annotations(it, why) }
    }

    fun model(name: String, why: String) {
        val c = node(name, why) ?: return
        if (c.access and ACC_INTERFACE != 0 && c.permittedSubclasses.isNullOrEmpty() &&
            (engine.kotlin(c) as? KotlinClassMetadata.Class)?.kmClass?.modality != Modality.SEALED) {
            engine.stop(name, "open interface", "[$id] $why")
            return
        }
        visit(c, why)
    }

    /** A parent contributes its members even when it is an open interface: reflection finds default getters there. */
    private fun parent(name: String, why: String) {
        node(name, why)?.let { visit(it, why) }
    }

    private fun visit(c: ClassNode, why: String) {
        val name = c.name.binaryName()
        register(name, why)
        if (seenModels.add(name)) pending.add(c)
    }

    fun finish() {
        while (pending.isNotEmpty()) inspect(pending.removeFirst())
    }

    private fun inspect(c: ClassNode) {
        val name = c.name.binaryName()
        annotations(c.visibleAnnotations, name)
        val itf = c.access and ACC_INTERFACE != 0
        val concrete = c.access and (ACC_ABSTRACT or ACC_ENUM) == 0
        val k = (engine.kotlin(c) as? KotlinClassMetadata.Class)?.kmClass
        val singleton = k?.kind == ClassKind.OBJECT
        for (f in c.fields) {
            val instance = f.access and (ACC_STATIC or ACC_SYNTHETIC) == 0
            if (singleton && f.name == "INSTANCE" || rule.fields && (instance || f.access and ACC_ENUM != 0)) {
                field(name, f.name, "model field")
                annotations(f.visibleAnnotations, "$name.${f.name}")
                if (instance) signature(f.signature, f.desc, "$name.${f.name}")
            }
        }
        val getters = k?.properties?.mapNotNull { it.getterSignature }.orEmpty().toSet()
        val setters = k?.properties?.mapNotNull { it.setterSignature }.orEmpty().toSet()
        val components = c.recordComponents.orEmpty().map { it.name to "()${it.descriptor}" }.toSet()
        for (m in c.methods) {
            val sig = JvmMethodSignature(m.name, m.desc)
            val instance = m.access and ACC_PUBLIC != 0 && m.access and (ACC_STATIC or ACC_BRIDGE or ACC_SYNTHETIC) == 0
            // An implementation overrides an abstract member of its interface, and is registered itself.
            if (itf && m.access and ACC_ABSTRACT != 0) continue
            val getter = sig in getters || (m.name to m.desc) in components || k == null && instance && m.beanGetter()
            val setter = instance && (sig in setters || k == null && m.beanSetter())
            val value = k?.isValue == true && m.name in VALUE_METHODS
            val constructor = concrete && m.isConstructor()
            if (getter || setter || value || constructor) {
                method(name, m, "model member")
                annotations(m, "$name.${m.name}")
                if (k == null) signature(m.signature, m.desc, "$name.${m.name}")
            }
        }
        for (component in c.recordComponents.orEmpty()) signature(component.signature, component.descriptor, "$name.${component.name}")
        for (p in k?.properties.orEmpty()) {
            if (p.getterSignature != null || rule.fields && p.fieldSignature != null) follow(p.returnType, "$name.${p.name}")
        }
        if (concrete) for (p in k?.constructors.orEmpty().flatMap { it.valueParameters }) follow(p.type, "$name constructor ${p.name}")
        for (t in k?.typeParameters.orEmpty()) for (b in t.upperBounds) follow(b, "bound of $name")
        for (t in k?.supertypes.orEmpty()) follow(t, "parent of $name", ::parent)
        for (sub in k?.sealedSubclasses.orEmpty()) model(sub.jvmName(), "sealed subclass of $name")
        for (sub in c.permittedSubclasses.orEmpty()) model(sub.binaryName(), "permitted subclass of $name")
        if (k == null) {
            if (c.signature != null) generic(c.signature, "parent of $name")
            for (parent in c.parents()) parent(parent, "parent of $name")
        }
    }

    fun follow(t: KmType, why: String, visit: (String, String) -> Unit = ::model) {
        val name = (t.classifier as? KmClassifier.Class)?.name?.jvmName()
        if (name != null) visit(name, why)
        for (arg in t.arguments) arg.type?.let { follow(it, "$why via $name") }
        t.outerType?.let { follow(it, why) }
    }

    fun signature(signature: String?, descriptor: String, why: String) {
        if (signature != null) {
            generic(signature, why, !descriptor.startsWith("("))
        } else {
            val type = Type.getType(descriptor)
            if (type.sort == Type.METHOD) {
                for (arg in type.argumentTypes) erased(arg, why)
                erased(type.returnType, why)
            } else erased(type, why)
        }
    }

    private fun erased(type: Type, why: String) {
        when (type.sort) {
            Type.ARRAY -> erased(type.elementType, why)
            Type.OBJECT -> model(type.className, why)
        }
    }

    private fun generic(signature: String, why: String, field: Boolean = false) {
        val reader = SignatureReader(signature)
        val visitor = ModelSignature { model(it, why) }
        if (field) reader.acceptType(visitor) else reader.accept(visitor)
    }

    private fun MethodNode.beanGetter(): Boolean {
        if (!desc.startsWith("()") || desc == "()V") return false
        return name.hasPrefix("get") || name.hasPrefix("is") && (desc == "()Z" || desc == "()Ljava/lang/Boolean;")
    }

    private fun MethodNode.beanSetter() = name.hasPrefix("set") && desc.endsWith(")V") && Type.getArgumentTypes(desc).size == 1

    private fun String.hasPrefix(prefix: String) = startsWith(prefix) && getOrNull(prefix.length)?.isUpperCase() == true

    private fun String.jvmName() = replace('.', '$').binaryName()

    companion object {
        private val VALUE_METHODS = setOf("constructor-impl", "constructor-impl\$default", "box-impl", "unbox-impl")
    }
}

/** Bounds are visited at their declarations. Following type variables again would recurse on T : Comparable<T>. */
private class ModelSignature(private val visit: (String) -> Unit) : SignatureVisitor(ASM9) {
    private var owner = ""
    override fun visitClassType(name: String) {
        owner = name.binaryName()
    }
    override fun visitInnerClassType(name: String) {
        owner += "$" + name
    }
    override fun visitTypeArgument(wildcard: Char) = ModelSignature(visit)
    override fun visitEnd() = visit(owner)
    override fun visitExceptionType(): SignatureVisitor? = null
}
