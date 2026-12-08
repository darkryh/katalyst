package io.github.darkryh.katalyst.discovery.model

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class PlanRoundTripTest {
    private fun plan(configBinders: List<Int>, sections: Map<String, ByteArray>) = PlanData(
        roots = listOf("app"), javaVersion = 21, classpath = ClasspathSeal("a", listOf("b"), "c", "d"),
        categories = mapOf("services" to listOf("app.S")), components = emptyList(), order = emptyList(), tables = emptyList(),
        configs = listOf("app.A", "app.B", "app.C"), routes = emptyList(), configBinders = configBinders, sections = sections,
    )

    private fun roundTrip(plan: PlanData): PlanData {
        val bytes = ByteArrayOutputStream().also { DataOutputStream(it).use { out -> PlanFormat.write(out, plan) } }.toByteArray()
        return DataInputStream(ByteArrayInputStream(bytes)).use(PlanFormat::read)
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
