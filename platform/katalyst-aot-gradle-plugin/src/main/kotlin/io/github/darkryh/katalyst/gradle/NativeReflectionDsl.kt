package io.github.darkryh.katalyst.gradle

import io.github.darkryh.katalyst.aot.NativeRule
import io.github.darkryh.katalyst.aot.NativeRule.Access
import io.github.darkryh.katalyst.aot.NativeRule.Selector
import org.gradle.api.Action
import org.gradle.api.model.ObjectFactory
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import javax.inject.Inject

/** Limits nested reflection blocks to their own operations. */
@DslMarker
annotation class NativeReflectionDsl

/** Classpath types selected by binary name, package, base type or annotation. */
class ClassSelector internal constructor(internal val kind: Selector, internal val names: Provider<List<String>>)

/** Functions selected by annotation, name or receiver. */
class FunctionSelector internal constructor(internal val rules: Provider<List<NativeRule>>)

/** Fields selected by annotation or name. */
class FieldSelector internal constructor(internal val rules: Provider<List<NativeRule>>)

/** Extra access for the entire graph rooted at one models call. */
@NativeReflectionDsl
open class ModelAccess {
    internal var includeFields = false

    /** Adds instance fields and enum constants, for libraries such as Gson that read and write fields directly. */
    fun fields() { includeFields = true }
}

/** Application metadata for the optional GraalVM build. */
@NativeReflectionDsl
abstract class KatalystNative @Inject constructor(objects: ObjectFactory) {
    /** Apply Native Build Tools to this application. Defaults to false. */
    val enabled: Property<Boolean> = objects.property(Boolean::class.java).convention(false)

    /** Additional compiler options for the main image and its PGO variants. */
    val buildArgs = objects.listProperty(String::class.java)

    internal val reflection = objects.newInstance(NativeReflectionRules::class.java)
    internal val tuning = objects.newInstance(NativePgo::class.java)
    internal var requested = false

    /** Configures profile-guided native compilation and independent verification. */
    fun pgo(action: Action<NativePgo>) {
        requested = true
        action.execute(tuning)
    }

    /** Adds rules for the linked image classpath. */
    fun reflection(action: Action<NativeReflectionRules>) = action.execute(reflection)
}

/** Lazy selectors resolved only by native tasks. */
@NativeReflectionDsl
abstract class NativeReflectionRules @Inject constructor(private val objects: ObjectFactory) {
    internal val rules = objects.listProperty(NativeRule::class.java)

    private fun literal(name: String): Provider<String> = objects.property(String::class.java).value(name)

    private fun select(kind: Selector, names: List<Provider<String>>): ClassSelector {
        require(names.isNotEmpty()) { "${kind.label} requires a name" }
        val values = objects.listProperty(String::class.java)
        names.forEach { values.add(it) }
        return ClassSelector(kind, values)
    }

    /** Exact JVM binary names. */
    fun classes(vararg names: String) = select(Selector.CLASSES, names.map(::literal))
    /** Exact JVM binary names from providers. */
    fun classes(name: Provider<String>, vararg more: Provider<String>) = select(Selector.CLASSES, listOf(name, *more))

    /** Packages and subpackages. */
    fun packages(vararg names: String) = select(Selector.PACKAGES, names.map(::literal))
    /** Packages and subpackages from providers. */
    fun packages(name: Provider<String>, vararg more: Provider<String>) = select(Selector.PACKAGES, listOf(name, *more))

    /** Transitive subtypes, excluding the base. */
    fun subtypesOf(name: String) = subtypesOf(literal(name))
    /** Transitive subtypes of the supplied binary name. */
    fun subtypesOf(name: Provider<String>) = select(Selector.SUBTYPES, listOf(name))

    /** Classes directly bearing the annotation. */
    fun annotatedWith(name: String) = annotatedWith(literal(name))
    /** Classes directly bearing the supplied annotation. */
    fun annotatedWith(name: Provider<String>) = select(Selector.ANNOTATED, listOf(name))

    private fun annotated(access: Access, name: Provider<String>, on: ClassSelector?): Provider<List<NativeRule>> {
        if (on == null) return name.map { listOf(NativeRule(access, null, emptyList(), it)) }
        val kind = on.kind
        return name.zip(on.names) { annotation, names -> listOf(NativeRule(access, kind, names, annotation)) }
    }

    /** Functions directly bearing the annotation. */
    fun functionsAnnotatedWith(name: String) = functionsAnnotatedWith(literal(name))
    /** Annotated functions in a receiver scope. */
    fun functionsAnnotatedWith(name: String, on: ClassSelector) = functionsAnnotatedWith(literal(name), on)
    /** Functions directly bearing the supplied annotation. */
    fun functionsAnnotatedWith(name: Provider<String>) = FunctionSelector(annotated(Access.CALLABLE, name, null))
    /** Supplied annotation restricted to a receiver scope. */
    fun functionsAnnotatedWith(name: Provider<String>, on: ClassSelector) = FunctionSelector(annotated(Access.CALLABLE, name, on))

    /** Public functions including inherited declarations. */
    fun publicFunctionsOf(on: ClassSelector): FunctionSelector {
        val kind = on.kind
        return FunctionSelector(on.names.map { listOf(NativeRule(Access.CALLABLE, kind, it)) })
    }

    /** One rule for each name, so a name that matches nothing fails the build on its own. */
    private fun named(access: Access, names: Array<out String>, on: ClassSelector): Provider<List<NativeRule>> {
        require(names.isNotEmpty()) { "Select members by at least one name" }
        val kind = on.kind
        val members = names.toList()
        return on.names.map { types -> members.map { NativeRule(access, kind, types, member = it) } }
    }

    /** Functions with one exact name, including calls with a positional class selector. */
    fun functionsNamed(name: String, on: ClassSelector) = FunctionSelector(named(Access.CALLABLE, arrayOf(name), on))

    /** Functions with one of these exact names and any visibility, such as lifecycle callbacks that a library looks up. */
    fun functionsNamed(vararg names: String, on: ClassSelector) = FunctionSelector(named(Access.CALLABLE, names, on))

    /** Declared fields with one exact name, including calls with a positional class selector. */
    fun fieldsNamed(name: String, on: ClassSelector) = FieldSelector(named(Access.FIELDS, arrayOf(name), on))

    /** Declared fields with one of these exact names, static ones included, such as a factory that a library looks up. */
    fun fieldsNamed(vararg names: String, on: ClassSelector) = FieldSelector(named(Access.FIELDS, names, on))

    /** Fields directly bearing the annotation. */
    fun fieldsAnnotatedWith(name: String) = fieldsAnnotatedWith(literal(name))
    /** Annotated fields restricted to declaring types. */
    fun fieldsAnnotatedWith(name: String, on: ClassSelector) = fieldsAnnotatedWith(literal(name), on)
    /** Fields directly bearing the supplied annotation. */
    fun fieldsAnnotatedWith(name: Provider<String>) = FieldSelector(annotated(Access.FIELDS, name, null))
    /** Supplied annotation restricted to declaring types. */
    fun fieldsAnnotatedWith(name: Provider<String>, on: ClassSelector) = FieldSelector(annotated(Access.FIELDS, name, on))

    /**
     * Functions that a library calls by reflection. Their parameter and result types are registered like [models],
     * with default arguments and the annotations that describe them.
     */
    fun callable(vararg selectors: FunctionSelector) {
        selectors.forEach { rules.addAll(it.rules) }
    }

    /** Single fields that a library reads or writes. Their types are not followed. */
    fun fields(vararg selectors: FieldSelector) {
        selectors.forEach { rules.addAll(it.rules) }
    }

    /** Classes that a library only creates. Nothing else is registered, and no other type is followed. */
    fun constructors(vararg selectors: ClassSelector) {
        for (selector in selectors) add(Access.CONSTRUCTORS, selector, false)
    }

    /**
     * Data that a library creates and reads: constructors, getters and setters, record components, and the same for
     * every type reached through them, such as list elements, parents and sealed subclasses.
     */
    fun models(vararg selectors: ClassSelector) {
        for (selector in selectors) add(Access.MODELS, selector, false)
    }

    /** Data with more access. The options apply to every type that this call reaches. */
    fun models(selector: ClassSelector, action: Action<ModelAccess>) {
        val access = objects.newInstance(ModelAccess::class.java)
        action.execute(access)
        add(Access.MODELS, selector, access.includeFields)
    }

    private fun add(access: Access, selector: ClassSelector, fields: Boolean) {
        val kind = selector.kind
        rules.add(selector.names.map { NativeRule(access, kind, it, fields = fields) })
    }
}
