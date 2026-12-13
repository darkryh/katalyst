package io.github.darkryh.katalyst.discovery.model

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PlanRoundTripTest {
    private fun plan(configBinders: List<Int>, sections: Map<String, ByteArray>) = PlanData(
        roots = listOf("app"), javaVersion = 21, classpath = ClasspathSeal("a", listOf("b"), "c", "d"),
        categories = DiscoveryRules.categories.associate { it.id to emptyList() },
        components = emptyList(), order = emptyList(), tables = emptyList(), mainClass = "app.Main",
        configs = listOf("app.A", "app.B", "app.C"), routes = emptyList(), configBinders = configBinders, sections = sections,
    )

    private fun encode(write: (DataOutputStream) -> Unit): ByteArray =
        ByteArrayOutputStream().also { DataOutputStream(it).use(write) }.toByteArray()

    private fun read(bytes: ByteArray): PlanData = DataInputStream(ByteArrayInputStream(bytes)).use(PlanFormat::read)

    private fun roundTrip(plan: PlanData): PlanData = read(encode { PlanFormat.write(it, plan) })

    @Test
    fun `plan rejects category order and binder inconsistencies`() {
        val valid = plan(listOf(0, 1, 2), emptyMap())
        val cases = listOf(
            valid.copy(categories = valid.categories + ("services" to listOf("app.Missing"))) to "categories reference",
            valid.copy(order = listOf("app.Missing")) to "registration order references",
            valid.copy(configBinders = listOf(0, 1)) to "binder counts differ",
            valid.copy(configBinders = listOf(0, 0, 1)) to "Duplicate config binder",
            valid.copy(configBinders = listOf(0, 1, 40)) to "call-site index",
            valid.copy(configBinders = listOf(0, 1, -2)) to "call-site index",
        )
        cases.forEach { (malformed, reason) ->
            assertContains(assertFailsWith<IllegalArgumentException> { roundTrip(malformed) }.message.orEmpty(), reason)
        }
    }

    @Test
    fun `plan rejects huge record counts and aggregate section bytes`() {
        val largeCount = encode {
            it.writeInt(PlanFormat.VERSION)
            it.writeInt(PlanFormat.GENERATED_ABI)
            it.writeBoolean(false)
            it.writeBoolean(true)
            it.writeInt(Int.MAX_VALUE)
        }
        assertContains(assertFailsWith<IllegalArgumentException> { read(largeCount) }.message.orEmpty(), "record count")
        val big = ByteArray(2 * 1024 * 1024)
        val tooLarge = plan(listOf(0, 1, 2), mapOf("one" to big, "two" to big, "three" to byteArrayOf(1)))
        assertContains(assertFailsWith<IllegalArgumentException> { roundTrip(tooLarge) }.message.orEmpty(), "section size")
        val oneTooLarge = tooLarge.copy(sections = mapOf("one" to ByteArray(big.size + 1)))
        assertContains(assertFailsWith<IllegalArgumentException> { roundTrip(oneTooLarge) }.message.orEmpty(), "section size")
    }

    @Test
    fun `plan rejects trailing data and a stale generated ABI`() {
        val valid = plan(listOf(0, 1, 2), emptyMap())
        val encoded = encode { PlanFormat.write(it, valid) }
        assertContains(assertFailsWith<IllegalArgumentException> { read(encoded + byteArrayOf(0)) }.message.orEmpty(), "trailing data")
        java.nio.ByteBuffer.wrap(encoded).putInt(4, PlanFormat.GENERATED_ABI + 1)
        assertContains(assertFailsWith<IllegalArgumentException> { read(encoded) }.message.orEmpty(), "generated AOT ABI version")
    }

    @Test
    fun `dependency labels and schema-only tables round trip and older plans still decode`() {
        val original = plan(listOf(0, 1, 2), emptyMap())
        val labeled = original.copy(classpath = original.classpath.copy(dependencyLabels = listOf("library.jar")))
        assertEquals(labeled, roundTrip(labeled))

        val schemaOnly = original.copy(tables = listOf("app.A", "app.B"), schemaOnlyTables = setOf("app.B"),
            tableSites = listOf(0, 1))
        assertEquals(schemaOnly, roundTrip(schemaOnly))
        val unknown = original.copy(tables = listOf("app.A"), schemaOnlyTables = setOf("app.Missing"))
        assertContains(assertFailsWith<IllegalArgumentException> { roundTrip(unknown) }.message.orEmpty(), "Schema-only tables")

        // Version eight lacked the trailing type and table-site lists (an empty list is one int).
        val encoded = encode { PlanFormat.write(it, original) }.dropLast(2 * Int.SIZE_BYTES).toByteArray()
        val versionEight = encoded.copyOf()
        java.nio.ByteBuffer.wrap(versionEight).putInt(8)
        assertEquals(original, read(versionEight))

        // Version seven also lacked the schema-only table list before them.
        val versionSeven = encoded.dropLast(Int.SIZE_BYTES).toByteArray()
        java.nio.ByteBuffer.wrap(versionSeven).putInt(7)
        assertEquals(original, read(versionSeven))

        // Version six also lacked the dependency label list before it.
        val versionSix = encoded.dropLast(2 * Int.SIZE_BYTES).toByteArray()
        java.nio.ByteBuffer.wrap(versionSix).putInt(6)
        assertEquals(original, read(versionSix))
    }

    @Test
    fun `registry types and table sites round trip and are validated`() {
        val original = plan(listOf(0, 1, 2), emptyMap())
        val linked = original.copy(tables = listOf("app.T", "app.U"), types = listOf("app.T", "java.util.List"),
            tableSites = listOf(PlanFormat.NO_CALL_SITE, 0))
        assertEquals(linked, roundTrip(linked))
        for ((malformed, reason) in listOf(
            linked.copy(types = listOf("app.T", "app.T")) to "Duplicate plan type",
            linked.copy(tableSites = listOf(0)) to "instance counts differ",
            linked.copy(tableSites = listOf(0, 2)) to "table call-site index",
        )) assertContains(assertFailsWith<IllegalArgumentException> { roundTrip(malformed) }.message.orEmpty(), reason)
    }

    @Test
    fun `a plan from the previous generated ABI says how to fix it`() {
        val encoded = encode { PlanFormat.write(it, plan(listOf(0, 1, 2), emptyMap())) }
        java.nio.ByteBuffer.wrap(encoded).putInt(8).putInt(1)
        assertEquals("generated AOT ABI version 1, expected 2. Rebuild the plan.",
            assertFailsWith<IllegalArgumentException> { read(encoded) }.message)
    }

    @Test
    fun `view index validates pool references nested budgets and class coverage`() {
        val valid = ViewIndex(listOf("app"), listOf(ViewIndex.Entry("app.A", listOf("java.lang.Object"), emptyList())), emptyMap())
        val encoded = encode { ViewIndex.write(it, valid) }
        fun readIndex(bytes: ByteArray) = DataInputStream(bytes.inputStream()).use(ViewIndex::read)
        val version = java.nio.ByteBuffer.wrap(encoded).int
        assertEquals("app.A", readIndex(encoded).classes.single().name)
        val badPool = encode { it.writeInt(version); it.writeInt(Int.MAX_VALUE) }
        assertContains(assertFailsWith<IllegalArgumentException> { readIndex(badPool) }.message.orEmpty(), "record count")
        val badReference = encode {
            it.writeInt(version)
            it.writeInt(1)
            it.writeUTF("app")
            it.writeInt(1)
            it.writeInt(1)
        }
        assertContains(assertFailsWith<IllegalArgumentException> { readIndex(badReference) }.message.orEmpty(), "string reference")
        val outside = encode { ViewIndex.write(it, ViewIndex(valid.roots, listOf(ViewIndex.Entry("third.A", emptyList(), emptyList())), emptyMap())) }
        assertContains(assertFailsWith<IllegalArgumentException> { readIndex(outside) }.message.orEmpty(), "outside coverage")
        val duplicate = encode { ViewIndex.write(it, ViewIndex(valid.roots, valid.classes + valid.classes, emptyMap())) }
        assertContains(assertFailsWith<IllegalArgumentException> { readIndex(duplicate) }.message.orEmpty(), "Duplicate view index class")
        assertContains(assertFailsWith<IllegalArgumentException> { readIndex(encoded + byteArrayOf(0)) }.message.orEmpty(), "trailing data")
    }

    @Test
    fun `config binders and opaque sections survive a round trip`() {
        val read = roundTrip(plan(listOf(0, PlanFormat.NO_CALL_SITE, 1), mapOf("scheduler" to byteArrayOf(1, 2, 3), "other" to byteArrayOf())))
        assertEquals(listOf(0, PlanFormat.NO_CALL_SITE, 1), read.configBinders)
        assertEquals(setOf("scheduler", "other"), read.sections.keys)
        assertContentEquals(byteArrayOf(1, 2, 3), read.sections.getValue("scheduler"))
        assertContentEquals(byteArrayOf(), read.sections.getValue("other"))
    }

    @Test
    fun `scheduler section round trips every field`() {
        val ref = SchedulerBytecode.MethodRef("app/S", "run", "()Lx/H;")
        val section = SchedulerSection(
            "app.KatalystSchedulerSites",
            listOf(
                SchedulerSection.SchedulerService(
                    "app.S", "app.S", "S",
                    listOf(
                        SchedulerSection.SchedulerMethod(
                            "run", ref, false, true, listOf(ref), 0, true,
                            listOf(SchedulerSection.Parameter("app.D", "d", "special", true)),
                        ),
                        SchedulerSection.SchedulerMethod("hidden", null, true, false, emptyList(), PlanFormat.NO_CALL_SITE),
                    ),
                ),
            ),
        )
        assertEquals(section, SchedulerSection.decode(section.encode()))
        assertContentEquals(section.encode(), section.encode(), "encoding is deterministic")
        assertEquals(SchedulerSection(null, emptyList()), SchedulerSection.decode(SchedulerSection(null, emptyList()).encode()))
    }
}
