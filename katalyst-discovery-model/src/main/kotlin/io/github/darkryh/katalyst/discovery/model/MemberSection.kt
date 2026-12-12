package io.github.darkryh.katalyst.discovery.model

import java.io.DataInputStream

/** Property accesses and the JVM-private routes, shared by runtime dispatch and native metadata generation. */
class MemberSection(plan: PlanData) {
    val exactRoutes = mutableMapOf<Triple<String, String, String>, RouteAccess>()
    val properties = mutableMapOf<String, List<PropertyAccess>>()

    init {
        plan.sections["di-members"]?.inputStream()?.let(::DataInputStream)?.use { input ->
            require(input.readInt() == 2) { "Unsupported linked DI member format" }
            repeat(input.count()) {
                val key = Triple(input.readUTF(), input.readUTF(), input.readUTF())
                val defaults = input.optionalUTF()
                val offset = input.readUnsignedByte().also { require(it <= 1) }
                val parameters = List(input.count()) {
                    PlanDependency(input.readUTF(), input.optionalUTF(), input.optionalUTF(),
                        input.readBoolean(), input.readBoolean(), open = true)
                }
                require(exactRoutes.put(key, RouteAccess(defaults, offset, parameters)) == null) {
                    "Duplicate exact route member: $key"
                }
            }
            repeat(input.count()) {
                val name = input.readUTF()
                val access = List(input.count()) {
                    PropertyAccess(input.readUTF(), input.readUTF(), input.readUTF(), input.optionalUTF(),
                        input.optionalUTF(), input.optionalUTF(), input.readInt(), input.readInt())
                }
                require(properties.put(name, access) == null) { "Duplicate property owner: $name" }
            }
            require(input.read() == -1) { "Unexpected trailing linked DI member data" }
        }
    }

    private fun DataInputStream.count(): Int = readInt().also { require(it in 0..available()) }

    private fun DataInputStream.optionalUTF(): String? = if (readBoolean()) readUTF() else null

    class RouteAccess(val defaults: String?, val maskOffset: Int, val parameters: List<PlanDependency>)

    class PropertyAccess(
        val name: String,
        val owner: String,
        val type: String,
        val getter: String?,
        val setter: String?,
        val field: String?,
        /** Index of the generated read and write, or [PlanFormat.NO_CALL_SITE] when that member is JVM-private. */
        val readSite: Int,
        val writeSite: Int,
    )
}
