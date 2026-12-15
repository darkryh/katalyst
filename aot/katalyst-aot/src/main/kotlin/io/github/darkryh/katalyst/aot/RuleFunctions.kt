package io.github.darkryh.katalyst.aot

import org.objectweb.asm.Opcodes.*
import org.objectweb.asm.Type
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.MethodNode
import kotlin.metadata.KmFunction
import kotlin.metadata.MemberKind
import kotlin.metadata.declaresDefaultValue
import kotlin.metadata.Visibility
import kotlin.metadata.kind
import kotlin.metadata.visibility
import kotlin.metadata.jvm.*

/** Resolve declarations against the requested receivers, even when their owners are outside the selection. */
internal fun RuleWalk.callable(selection: Set<String>?): Int {
    val annotation = rule.annotation
    val owners = sortedMapOf<String, MutableSet<String>>()
    if (annotation != null) {
        for (owner in engine.candidates(annotation, false)) {
            val receivers = engine.receivers(owner).filterTo(sortedSetOf()) { selection == null || it in selection }
            if (selection == null || owner in selection || receivers.isNotEmpty()) owners[owner] = receivers
        }
    } else {
        for (receiver in checkNotNull(selection)) {
            for (owner in engine.ancestors(receiver) + receiver) {
                owners.getOrPut(owner) { sortedSetOf() }.add(receiver)
            }
        }
    }
    var count = 0
    for ((owner, receivers) in owners) {
        val c = node(owner, "callable owner") ?: continue
        val functions = functions(c)
        for (m in c.methods) {
            if (m.name.startsWith('<') || m.access and (ACC_BRIDGE or ACC_SYNTHETIC) != 0) continue
            val f = functions?.get(JvmMethodSignature(m.name, m.desc))
            if (annotation != null) {
                if (!m.annotated(annotation)) continue
            } else if (rule.member != null) {
                if (m.name != rule.member) continue
            } else {
                if (m.access and ACC_PUBLIC == 0 || m.name + m.desc.substringBeforeLast(')') in OBJECT_METHODS) continue
                if (functions != null && !(f?.kind == MemberKind.DECLARATION && f.visibility == Visibility.PUBLIC) &&
                    !m.annotated("kotlin.jvm.JvmStatic")) continue
            }
            val inherited = m.access and (ACC_PRIVATE or ACC_STATIC) == 0
            if (!inherited && selection != null && owner !in selection) continue
            val why = "$owner.${m.name}${m.desc}"
            include(c, m, f, why)
            count++
            if (!inherited) continue
            for (receiver in receivers) {
                val target = node(receiver, why) ?: continue
                register(receiver, "receiver of $why")
                hierarchy(receiver)
                annotations(target.visibleAnnotations, receiver)
                if (receiver == owner) continue
                for (candidate in engine.ancestors(receiver) + receiver) {
                    if (candidate == owner || candidate != receiver && owner !in engine.ancestors(candidate)) continue
                    val child = node(candidate, "override of $why") ?: continue
                    val overrides = child.methods.filter {
                        it.name == m.name && it.desc.substringBefore(')') == m.desc.substringBefore(')') &&
                            it.access and (ACC_STATIC or ACC_PRIVATE) == 0
                    }
                    for (over in overrides) {
                        include(child, over, functions(child)?.get(JvmMethodSignature(over.name, over.desc)), "override of $why")
                    }
                }
            }
        }
    }
    return count
}

private val OBJECT_METHODS = setOf("equals(Ljava/lang/Object;", "hashCode(", "toString(")

private fun RuleWalk.functions(c: ClassNode): Map<JvmMethodSignature?, KmFunction>? {
    val functions = when (val k = engine.kotlin(c)) {
        is KotlinClassMetadata.Class -> k.kmClass.functions
        is KotlinClassMetadata.FileFacade -> k.kmPackage.functions
        is KotlinClassMetadata.MultiFileClassPart -> k.kmPackage.functions
        else -> return null
    }
    return functions.associateBy { it.signature }
}

/** Reflection asks every parent for its members when it lists the functions of a class. */
private fun RuleWalk.hierarchy(name: String) {
    for (parent in engine.ancestors(name)) if (node(parent, "parent of $name") != null) register(parent, "parent of $name")
}

private fun RuleWalk.include(c: ClassNode, m: MethodNode, f: KmFunction?, why: String) {
    val owner = c.name.binaryName()
    method(owner, m, why)
    annotations(c.visibleAnnotations, owner)
    annotations(m, why)
    hierarchy(owner)
    if (f == null) {
        signature(m.signature, m.desc, why)
    } else {
        f.receiverParameterType?.let { follow(it, "extension receiver of $why") }
        for (p in f.valueParameters) follow(p.type, "$why parameter ${p.name}")
        for (t in f.typeParameters) for (b in t.upperBounds) follow(b, "bound of $why")
        follow(f.returnType, "result of $why")
    }
    if (m.annotated("kotlin.jvm.JvmStatic")) {
        val companion = (engine.kotlin(c) as? KotlinClassMetadata.Class)?.kmClass?.companionObject
        if (companion != null) {
            val other = node("$owner\$$companion", why)
            val original = other?.methods?.find { it.name == m.name && it.desc == m.desc }
            if (original != null) include(other, original, functions(other)?.get(JvmMethodSignature(m.name, m.desc)), why)
        }
    }
    if (f == null || f.valueParameters.none { it.declaresDefaultValue }) return
    val receiver = if (m.access and ACC_STATIC == 0) "L${c.name};" else ""
    val args = m.desc.substringAfter('(').substringBefore(')')
    val masks = "I".repeat((f.valueParameters.size + 31) / 32)
    val desc = "($receiver$args${masks}Ljava/lang/Object;)" + m.desc.substringAfter(')')
    val name = m.name + "\$default"
    fun bridge(node: ClassNode): Boolean {
        val default = node.methods.firstOrNull { it.name == name && it.desc == desc } ?: return false
        method(node.name.binaryName(), default, "defaults of $why")
        return true
    }
    if (!bridge(c) && c.access and ACC_INTERFACE != 0) node("$owner\$DefaultImpls", why)?.let(::bridge)
}
