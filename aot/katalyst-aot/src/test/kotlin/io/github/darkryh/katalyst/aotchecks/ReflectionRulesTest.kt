package io.github.darkryh.katalyst.aotchecks

import io.github.darkryh.katalyst.aot.*
import io.github.darkryh.katalyst.aot.NativeRule.Access.*
import io.github.darkryh.katalyst.aot.NativeRule.Selector.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.*
import java.io.File
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.security.MessageDigest
import java.util.jar.*
import kotlin.reflect.full.declaredMemberProperties
import kotlin.reflect.jvm.javaGetter
import kotlin.reflect.jvm.javaSetter
import kotlin.reflect.KMutableProperty
import kotlin.test.*

private annotation class NestedValue(val text: String)
private annotation class Invoke(val nested: Array<NestedValue> = [NestedValue("default")])
private annotation class Prompt(val description: String)
@Retention(AnnotationRetention.BINARY)
private annotation class Indexed

@JvmInline private value class Code(val value: String)
private enum class Mode { A, B }
private class Start(val end: End?, val modes: List<Mode>, val codes: Array<List<Code>>)
private class End(val start: Start?)
private open class Parent<T>(var item: T)
private class Box(item: Start) : Parent<Start>(item) {
    inner class Inner(val nested: Nested)
    class Nested(val id: Int = 42)
}
private sealed interface Result {
    object Absent : Result
    sealed class Status : Result {
        class Found(val details: Box.Inner) : Status()
    }
}
@Serializable private data class Wire(val count: Int = 3)
private interface Plugin
private abstract class AbstractTools : Plugin {
    @Invoke open suspend fun query(@Prompt("code") code: Code, size: Int = 1): List<Box.Nested> = emptyList()
    fun ignored() = Unit
}
private class Inherited : AbstractTools()
private class OverridingTools : AbstractTools() {
    override suspend fun query(code: Code, size: Int): List<Box.Nested> = emptyList()
}
private class Unrelated {
    @Invoke fun notSelected() = Unit
}
@Prompt("tools")
private class Tools {
    @Invoke private fun String.message(@Prompt("to") to: Code = Code("x")) = this + to.value
    @Invoke protected fun runTask(x: Int) = x
    fun helper() = Unit
    companion object {
        @JvmStatic @Invoke fun work(n: Int = 1) = n
    }
}
private interface Labelled { val label: String get() = "label" }
private enum class Tier(val code: Code) : Labelled { FREE(Code("f")), PRO(Code("p")) { override val label get() = "pro" } }
private class Hidden(val id: Int)
private class Dependency(val unused: Hidden)
private class Plain(source: Mode) {
    private val dependency = Dependency(Hidden(1))
    val text = source.name + dependency
}
private data class Shared(val pair: Pair<End, UInt>, val wait: kotlin.time.Duration) : Labelled
private class Holder {
    companion object
    fun lambda() = Runnable { println(Mode.A) }
}
private class Exposed {
    fun visible() = 1
    internal fun module() = 2
    override fun toString() = "x"
}
@Indexed private fun Box.Nested.topLevel(size: Int = 0) = size

class ReflectionRulesTest {
    @TempDir lateinit var temp: File

    private val classpath = listOf(javaClass, RuleJava::class.java).map { File(it.protectionDomain.codeSource.location.toURI()) }.distinct()
    private val result = mutableMapOf<String, NativeReflection.Access>()
    private lateinit var report: String

    private fun scan(vararg rules: NativeRule, entries: List<File> = classpath): String {
        ClassFiles(emptyList(), entries, 25).use { files ->
            val index = NativeIndex()
            entries.forEach { index.add(files, it, temp, 25, MessageDigest.getInstance("SHA-256").digest(it.path.toByteArray())) }
            val engine = ReflectionRules(files, index)
            result.clear()
            result.putAll(engine.expand(rules.toList()))
            report = engine.report()
            return NativeReflection(files).apply { merge(result) }.json()
        }
    }

    private fun models(vararg roots: Class<*>, fields: Boolean = false) =
        NativeRule(MODELS, CLASSES, roots.map { it.name }, fields = fields)

    private fun entry(type: Class<*>) = result[type.name] ?: fail("Missing ${type.name}\n$report")

    private fun covers(e: Executable) {
        val expected = (if (e is Method) e.name else "<init>") to e.parameterTypes.map { it.typeName }
        assertContains(entry(e.declaringClass).methods, expected, e.toString())
    }

    @Test
    fun kotlinPropertiesAndConstructorOracle() {
        scan(models(Box::class.java, Result::class.java, Wire::class.java, fields = true))
        for (type in listOf(Box::class, Parent::class, Start::class, End::class, Box.Inner::class, Box.Nested::class,
            Result.Status::class, Result.Status.Found::class, Code::class, Wire::class)) {
            val constructors = type.java.declaredConstructors.filterNot { "SerializationConstructorMarker" in it.toString() }
            if (type.isSealed) assertTrue(entry(type.java).methods.none { it.first == "<init>" }) else constructors.forEach(::covers)
            for (p in type.declaredMemberProperties) {
                p.javaGetter?.let(::covers)
                (p as? KMutableProperty<*>)?.javaSetter?.let(::covers)
            }
            val fields = type.java.declaredFields.filter { !it.isSynthetic && !Modifier.isStatic(it.modifiers) }
            assertEquals(fields.map { it.name }.toSet(), entry(type.java).fields)
        }
        scan(models(Wire::class.java), entries = classpath + File(Serializable::class.java.protectionDomain.codeSource.location.toURI()))
        covers(Serializable::class.java.getMethod("with"))
        assertTrue(entry(Wire::class.java).methods.none { "SerializationConstructorMarker" in it.toString() })
        scan(models(Box::class.java, Result::class.java, fields = true))
        assertContains(entry(Result.Absent::class.java).fields, "INSTANCE")
        assertEquals(Mode.entries.map { it.name }.toSet(), entry(Mode::class.java).fields)
        assertContains(report, "sealed subclass")
        assertContains(report, "Any")
        assertContains(report, "Kotlin boundary")
    }

    @Test
    fun fieldsAreLocalAndOrderIndependent() {
        val one = models(Start::class.java, fields = true)
        val two = models(Box::class.java)
        val three = models(Box.Nested::class.java)
        val json = scan(one, two, three)
        val text = report
        assertTrue(entry(Parent::class.java).fields.isEmpty())
        assertTrue(entry(Box.Nested::class.java).fields.isEmpty())
        assertContains(entry(End::class.java).fields, "start")
        assertEquals(json, scan(three, two, one, one))
        assertEquals(text, report)
        assertFalse("allDeclared" in json)
        assertFalse("condition" in json)
    }

    @Test
    fun javaBeanRecordAndGenericOracle() {
        scan(models(RuleJava.Root::class.java, RuleJava.Choice::class.java))
        val bean = RuleJava.Bean::class.java
        for (property in java.beans.Introspector.getBeanInfo(bean, Any::class.java).propertyDescriptors) {
            property.readMethod?.let(::covers)
            property.writeMethod?.let(::covers)
        }
        assertFalse(entry(bean).methods.any { it.first == "setWrong" || it.first == "setBad" })
        RuleJava.Root::class.java.declaredConstructors.forEach(::covers)
        for (type in listOf(RuleJava.Box::class.java, RuleJava.Leaf::class.java, RuleJava.A::class.java, RuleJava.B::class.java)) {
            type.recordComponents.forEach { covers(it.accessor) }
            type.declaredConstructors.forEach(::covers)
        }
        assertContains(report, "platform")
    }

    @Test
    fun inheritedSuspendDefaultsAndAnnotations() {
        scan(NativeRule(CALLABLE, SUBTYPES, listOf(Plugin::class.java.name), Invoke::class.java.name))
        entry(Inherited::class.java)
        assertFalse(Unrelated::class.java.name in result)
        val owner = AbstractTools::class.java
        owner.declaredMethods.filter { it.name.startsWith("query") && !it.name.endsWith("suspendImpl") }.forEach(::covers)
        OverridingTools::class.java.declaredMethods.filter { it.name.startsWith("query") }.forEach(::covers)
        for (type in listOf(Invoke::class.java, NestedValue::class.java, Prompt::class.java)) type.declaredMethods.forEach(::covers)
        val code = Code::class.java
        code.declaredMethods.filter { it.name in setOf("box-impl", "unbox-impl", "constructor-impl") }.forEach(::covers)
        entry(Box.Nested::class.java)
        assertFalse(entry(owner).methods.any { it.first == "ignored" })
        assertTrue(entry(Inherited::class.java).methods.isEmpty())
    }

    @Test
    fun staticPrivateExtensionAndTopLevel() {
        scan(NativeRule(CALLABLE, CLASSES, listOf(Tools::class.java.name), Invoke::class.java.name),
            NativeRule(CALLABLE, null, emptyList(), Indexed::class.java.name))
        for (type in listOf(Tools::class.java, Tools.Companion::class.java, Class.forName(javaClass.name + "Kt"))) {
            type.declaredMethods.filter { it.name != "helper" && !it.name.startsWith("access$") }.forEach(::covers)
        }
        entry(Box.Nested::class.java)
        assertFalse(entry(Tools::class.java).methods.any { it.first == "helper" })
    }

    @Test
    fun javaDefaultDiamondAndBinaryAnnotations() {
        val marker = RuleJava.Mark::class.java.name
        scan(NativeRule(CALLABLE, SUBTYPES, listOf(RuleJava.Service::class.java.name), marker))
        RuleJava.Service::class.java.declaredMethods.forEach(::covers)
        entry(RuleJava.Child::class.java)
        RuleJava.Replacement::class.java.declaredMethods.filter { it.name == "handle" }.forEach(::covers)
        assertFalse(RuleJava.Host::class.java.name in result)
        scan(NativeRule(CALLABLE, null, emptyList(), marker))
        RuleJava.Host::class.java.declaredMethods.filter { it.name == "hidden" || it.name == "internal" }.forEach(::covers)
        assertFalse(entry(RuleJava.Host::class.java).methods.any { it.first == "helper" })
        scan(NativeRule(CALLABLE, SUBTYPES, listOf(RuleJava.Service::class.java.name)))
        RuleJava.Replacement::class.java.declaredMethods.forEach(::covers)
        scan(NativeRule(CONSTRUCTORS, ANNOTATED, listOf(marker)))
        assertEquals(setOf(RuleJava.Box::class.java.name), result.keys)
        assertTrue(result.values.single().methods.all { it.first == "<init>" })
        scan(NativeRule(FIELDS, CLASSES, listOf(RuleJava.Bean::class.java.name), marker))
        assertEquals(setOf(RuleJava.Bean::class.java.name), result.keys)
        assertEquals(setOf("id"), result.values.single().fields)
        assertTrue(result.values.single().methods.isEmpty())
    }

    @Test
    fun unconditionalAndConditionalAccessCoexist() {
        ClassFiles(emptyList(), classpath, 25).use { files ->
            val reflection = NativeReflection(files)
            reflection.type("Model", "Loader").fields += listOf("common", "conditional")
            reflection.type("Model", "Other").fields += "common"
            reflection.merge(mapOf("Model" to NativeReflection.Access().apply { fields += "common" }))
            val rows = Json.parseToJsonElement(reflection.json()).jsonObject.getValue("reflection").jsonArray.map { it.jsonObject }
            assertEquals(2, rows.size)
            assertContains(rows.single { "condition" !in it }.toString(), "common")
            val guarded = rows.single { "condition" in it }.toString()
            assertContains(guarded, "Loader")
            assertContains(guarded, "conditional")
            assertFalse("common" in guarded)
        }
    }

    @Test
    fun `enum properties and interface getters are models`() {
        scan(models(Tier::class.java))
        val tier = entry(Tier::class.java)
        assertTrue(tier.methods.any { it.first == "getCode-" || it.first.startsWith("getCode") })
        assertTrue(tier.methods.none { it.first == "<init>" })
        // Compiled as a default method of the interface, so reflection finds it there.
        Labelled::class.java.declaredMethods.filter { it.isDefault }.forEach(::covers)
        entry(Code::class.java)
    }

    @Test
    fun `only reachable property types and constructor parameters are followed`() {
        scan(models(Plain::class.java))
        entry(Mode::class.java)
        assertFalse(Dependency::class.java.name in result, report)
        assertFalse(Hidden::class.java.name in result, report)
        scan(models(Plain::class.java, fields = true))
        entry(Hidden::class.java)
        scan(models(RuleJava.Immutable::class.java))
        entry(RuleJava.Leaf::class.java)
    }

    @Test
    fun `Kotlin data and value classes are models`() {
        scan(models(Shared::class.java), entries = classpath + File(Pair::class.java.protectionDomain.codeSource.location.toURI()))
        Pair::class.java.declaredConstructors.forEach(::covers)
        covers(Pair::class.java.getMethod("getFirst"))
        entry(End::class.java)
        UInt::class.java.declaredMethods.filter { it.name in setOf("box-impl", "unbox-impl") }.forEach(::covers)
        assertContains(result.keys, "kotlin.time.Duration")
    }

    @Test
    fun `a package selects declared models only`() {
        scan(NativeRule(MODELS, PACKAGES, listOf(javaClass.packageName)))
        entry(Holder::class.java)
        assertFalse(Holder.Companion::class.java.name in result)
        assertFalse(Wire::class.java.name + "\$\$serializer" in result)
        assertFalse(javaClass.name + "Kt" in result)
        for (name in result.keys) {
            val type = Class.forName(name, false, javaClass.classLoader)
            assertFalse(type.isSynthetic || type.isAnonymousClass, name)
        }
    }

    @Test
    fun `public functions leave out internal ones and Object methods`() {
        scan(NativeRule(CALLABLE, CLASSES, listOf(Exposed::class.java.name)))
        assertEquals(setOf("visible"), entry(Exposed::class.java).methods.map { it.first }.toSet())
    }

    @Test
    fun `members are selected by name with any visibility`() {
        val registry = RuleJava.Registry::class.java
        scan(
            NativeRule(FIELDS, CLASSES, listOf(registry.name), member = "FACTORY"),
            NativeRule(CALLABLE, CLASSES, listOf(registry.name), member = "afterLoad"),
        )
        assertEquals(setOf("FACTORY"), entry(registry).fields)
        assertEquals(setOf("afterLoad"), entry(registry).methods.map { it.first }.toSet())
        entry(RuleJava.Leaf::class.java)
        assertContains(report, "fields(fieldsNamed(\"FACTORY\", on = classes(")
        assertContains(report, "callable(functionsNamed(\"afterLoad\", on = classes(")
        val error = assertFailsWith<IllegalStateException> {
            scan(NativeRule(FIELDS, CLASSES, listOf(registry.name), member = "MISSING"))
        }
        assertContains(error.message!!, "None of the selected types declares MISSING")
    }

    @Test
    fun `callable types register their hierarchy for reflective lookups`() {
        scan(NativeRule(CALLABLE, SUBTYPES, listOf(Plugin::class.java.name), Invoke::class.java.name))
        assertTrue(entry(Plugin::class.java).methods.isEmpty())
    }

    @Test
    fun `a rule that registers nothing fails`() {
        val open = assertFailsWith<IllegalStateException> { scan(models(Plugin::class.java)) }
        assertContains(open.message!!, "subtypesOf")
        assertFailsWith<IllegalStateException> { scan(NativeRule(CONSTRUCTORS, CLASSES, listOf(Plugin::class.java.name))) }
        val prefix = assertFailsWith<IllegalStateException> {
            scan(NativeRule(MODELS, PACKAGES, listOf(javaClass.packageName.dropLast(1))))
        }
        assertContains(prefix.message!!, "No matches")
        val misplaced = assertFailsWith<IllegalStateException> {
            scan(NativeRule(CALLABLE, null, emptyList(), RuleJava.OnField::class.java.name))
        }
        assertContains(misplaced.message!!, "marks fields")
    }

    @Test
    fun `the report names each boundary once`() {
        scan(models(Box::class.java, Wire::class.java, Start::class.java))
        assertEquals(1, report.lines().count { it.startsWith("kotlin.Int ") }, report)
        assertContains(report, "[1] models(classes(")
        val why = report.substringAfter("\n${Mode::class.java.name} ").lines()[1]
        assertContains(why, "[1] ${Start::class.java.name}")
    }

    @Test
    fun `the first of two equal class names wins`() {
        val name = RuleJava.Leaf::class.java.name
        val path = name.replace('.', '/') + ".class"
        fun jar(file: String, version: Int?, type: ByteArray) = temp.resolve(file).also { target ->
            val manifest = Manifest().apply {
                mainAttributes.putValue("Manifest-Version", "1.0")
                if (version != null) mainAttributes.putValue("Multi-Release", "true")
            }
            JarOutputStream(target.outputStream(), manifest).use { out ->
                fun put(at: String, bytes: ByteArray) { out.putNextEntry(JarEntry(at)); out.write(bytes); out.closeEntry() }
                put(path, if (version == null) type else original(name))
                if (version != null) put("META-INF/versions/$version/$path", type)
            }
        }
        fun with(field: String) = ClassWriter(0).also {
            it.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name.replace('.', '/'), null, "java/lang/Object", null)
            it.visitField(Opcodes.ACC_PRIVATE, field, "I", null, null).visitEnd()
        }.toByteArray()
        val rule = models(RuleJava.Leaf::class.java, fields = true)
        scan(rule, entries = listOf(jar("a.jar", null, with("first")), jar("b.jar", null, with("second"))))
        assertEquals(setOf("first"), entry(RuleJava.Leaf::class.java).fields)
        assertContains(report, "b.jar shadowed by a.jar")
        scan(rule, entries = listOf(jar("mr.jar", 21, with("versioned"))))
        assertEquals(setOf("versioned"), entry(RuleJava.Leaf::class.java).fields)
    }

    @Test
    fun `missing types and unreadable metadata are reported`() {
        val name = "broken.Model"
        val bytes = ClassWriter(0).also {
            it.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "broken/Model", null, "java/lang/Object", null)
            it.visitAnnotation("Lkotlin/Metadata;", true).apply {
                visit("k", 1)
                visit("mv", intArrayOf(99, 0, 0))
                visitArray("d1").apply { visit(null, "garbage"); visitEnd() }
                visitEnd()
            }
            it.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_ABSTRACT, "getPart", "()Lbroken/Gone;", null, null).visitEnd()
        }.toByteArray()
        val root = temp.resolve("broken-root").also { it.resolve("broken").mkdirs() }
        root.resolve("broken/Model.class").writeBytes(bytes)
        scan(NativeRule(MODELS, CLASSES, listOf(name)), entries = listOf(root))
        assertContains(result.getValue(name).methods.map { it.first }, "getPart")
        assertContains(report, "broken.Gone (missing class)")
        assertContains(report, "unreadable Kotlin metadata")
    }

    private fun original(name: String) =
        javaClass.classLoader.getResourceAsStream(name.replace('.', '/') + ".class")!!.use { it.readBytes() }
}
