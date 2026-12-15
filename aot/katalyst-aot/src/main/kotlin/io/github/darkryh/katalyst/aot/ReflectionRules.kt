package io.github.darkryh.katalyst.aot

import io.github.darkryh.katalyst.aot.NativeRule.Access
import io.github.darkryh.katalyst.aot.NativeRule.Selector
import io.github.darkryh.katalyst.aot.spi.KotlinFacts
import org.objectweb.asm.Opcodes.*
import org.objectweb.asm.Type
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.MethodNode
import kotlin.metadata.ClassKind
import kotlin.metadata.isData
import kotlin.metadata.isValue
import kotlin.metadata.jvm.KotlinClassMetadata
import kotlin.metadata.kind

internal class ReflectionRules(private val files: ClassFiles, private val index: NativeIndex) {
    private val entries = sortedMapOf<String, NativeReflection.Access>()
    private val reasons = sortedMapOf<String, MutableSet<String>>()
    private val stops = sortedMapOf<String, MutableSet<String>>()
    private val totals = mutableListOf<String>()
    private val metadata = mutableMapOf<String, KotlinClassMetadata?>()
    private val platform = mutableMapOf<String, Boolean>()

    fun expand(rules: List<NativeRule>): Map<String, NativeReflection.Access> {
        NativeRule.canonical(rules).forEachIndexed { position, rule ->
            val selection = rule.selector?.let { select(rule, it) }
            val walk = RuleWalk(this, rule, position + 1)
            val matches = when (rule.access) {
                Access.CALLABLE -> walk.callable(selection)
                Access.FIELDS -> walk.fields(selection)
                Access.MODELS -> selection.orEmpty().count { name ->
                    val named = rule.selector == Selector.CLASSES
                    (named || declared(name)) && walk.model(name, "selected").let { name in walk.types }
                }
                Access.CONSTRUCTORS -> {
                    selection.orEmpty().forEach(walk::constructors)
                    walk.members.size
                }
            }
            if (matches == 0) empty(rule)
            walk.finish()
            totals += "[${position + 1}] $rule: $matches matches, ${walk.types.size} types, ${walk.members.size} members"
        }
        return entries
    }

    private fun select(rule: NativeRule, selector: Selector): Set<String> {
        val result = sortedSetOf<String>()
        for (name in rule.names) {
            val matches = when (selector) {
                Selector.CLASSES -> listOfNotNull(name.takeIf(index.classes::containsKey))
                Selector.PACKAGES -> index.classes.keys.filter { it.startsWith("$name.") }
                Selector.ANNOTATED -> index.annotations[name].orEmpty()
                Selector.SUBTYPES -> index.descendants(name)
            }
            if (matches.isEmpty()) empty(rule, name)
            result.addAll(matches)
        }
        return result
    }

    private fun empty(rule: NativeRule, name: String? = rule.annotation): Nothing {
        val hint = when {
            rule.member != null && name == null -> "None of the selected types declares ${rule.member}."
            rule.annotation == null && (name ?: rule.names.first()) in index.classes ->
                "The selected types are interfaces or have nothing to register. Select implementations with subtypesOf(...)."
            name in index.fields && rule.access == Access.CALLABLE -> "Annotation $name marks fields."
            name in index.functions && rule.access == Access.FIELDS -> "Annotation $name marks functions."
            rule.selector == Selector.SUBTYPES && name in index.classes -> "$name has no matching implementations."
            name != null -> index.classes.keys.filter { it.substringAfterLast('.') == name.substringAfterLast('.') && it != name }
                .minOrNull()?.let { "Did you mean $it?" }.orEmpty()
            else -> ""
        }
        error("No matches for $rule. $hint".trimEnd())
    }

    fun report(): String = buildString {
        appendLine("Reflection rules")
        totals.forEach { appendLine(it) }
        appendLine("\nUnconditional registrations")
        for ((name, access) in entries) {
            appendLine("$name [${index.classes[name]?.origin?.name}]")
            val paths = reasons.getValue(name)
            for (path in paths.take(5)) appendLine("  because $path")
            if (paths.size > 5) appendLine("  and ${paths.size - 5} more reasons")
            for (field in access.fields) appendLine("  field $field")
            for ((method, args) in access.methods) appendLine("  $method(${args.joinToString()})")
        }
        appendLine("\nBoundaries and skipped types")
        for ((type, paths) in stops) {
            appendLine("$type <- ${paths.min()}" + if (paths.size > 1) " and ${paths.size - 1} more" else "")
        }
        index.shadowed.filterKeys { it in entries }.toSortedMap().forEach { (name, jars) ->
            for (jar in jars) appendLine("$name in $jar shadowed by ${index.classes.getValue(name).origin.name}")
        }
    }

    fun candidates(annotation: String, field: Boolean): List<String> =
        (if (field) index.fields else index.functions)[annotation].orEmpty().sorted()

    fun receivers(owner: String): Set<String> = (index.descendants(owner) + owner).filterTo(sortedSetOf()) {
        index.classes.getValue(it).access and (ACC_INTERFACE or ACC_ABSTRACT) == 0
    }

    fun ancestors(name: String) = index.ancestors(name)

    fun stop(type: String, reason: String, path: String) {
        stops.getOrPut("$type ($reason)") { sortedSetOf() }.add(path)
    }

    /** Leaves out what the compiler adds to a package. A named class is always taken as it is. */
    private fun declared(name: String): Boolean {
        val node = files.facts(name) ?: return false
        if (node.access and (ACC_SYNTHETIC or ACC_ANNOTATION) != 0 || node.outerMethod != null) return false
        // Anonymous classes have no simple name. Kotlin does not always record an enclosing method for them.
        if (node.innerClasses.any { it.name == node.name && it.innerName == null }) return false
        return when (val kotlin = kotlin(node)) {
            null -> true
            is KotlinClassMetadata.Class -> kotlin.kmClass.kind != ClassKind.COMPANION_OBJECT
            else -> false
        }
    }

    /** Kotlin's own data and value classes, such as Pair and UInt, are ordinary models to a library. */
    private fun kotlinModel(name: String): Boolean {
        if (!name.startsWith("kotlin.") || name !in index.classes) return false
        val kotlin = kotlin(files.facts(name) ?: return false) as? KotlinClassMetadata.Class ?: return false
        return kotlin.kmClass.isData || kotlin.kmClass.isValue
    }

    /** Libraries read the values of kotlinx annotations, so only the language's own annotations are a boundary. */
    fun annotation(name: String, why: String): ClassNode? =
        if (name.startsWith("kotlinx.") && name in index.classes) files.facts(name) else node(name, why)

    fun node(name: String, why: String): ClassNode? {
        val reason = when {
            name == "java.lang.Object" || name == "kotlin.Any" -> "Any"
            (name.startsWith("kotlin.") || name.startsWith("kotlinx.")) && !kotlinModel(name) -> "Kotlin boundary"
            platform.getOrPut(name) { files.isPlatform(name) } -> "platform"
            name !in index.classes -> "missing class"
            else -> return files.facts(name)
        }
        stop(name, reason, why)
        return null
    }

    fun kotlin(node: ClassNode): KotlinClassMetadata? {
        if (node.name in metadata) return metadata[node.name]
        val value = try {
            KotlinFacts.readMetadata(node)
        } catch (e: Exception) {
            stop(node.name.binaryName(), "unreadable Kotlin metadata, using JVM signatures", e.toString())
            null
        }
        metadata[node.name] = value
        return value
    }

    fun entry(name: String): NativeReflection.Access = entries.getValue(name)

    fun register(name: String, why: String): NativeReflection.Access {
        reasons.getOrPut(name) { sortedSetOf() }.add(why)
        return entries.getOrPut(name) { NativeReflection.Access() }
    }
}

internal fun MethodNode.annotated(name: String): Boolean =
    (visibleAnnotations.orEmpty() + invisibleAnnotations.orEmpty()).any { Type.getType(it.desc).className == name }

internal fun MethodNode.isConstructor() = name == "<init>" && !desc.contains("Lkotlinx/serialization/internal/SerializationConstructorMarker;")
