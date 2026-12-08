package io.github.darkryh.katalyst.discovery.model

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * The scheduler's section of the boot plan: for every service class the linker saw, the scheduler candidate methods,
 * the outcome of the bytecode proof for each, and how to invoke it. Written by the build-side scheduler contributor,
 * read by the optional runtime scheduler module (it is opaque to core).
 */
data class SchedulerSection(
    /** Binary name of the generated class implementing the runtime's method-site interface, or null when no method is directly callable. */
    val sitesClass: String?,
    val services: List<SchedulerService>,
) {
    data class SchedulerService(
        /** Binary name of the concrete service class. */
        val type: String,
        /** Kotlin `qualifiedName` (or `simpleName`): the primary ordering key of candidates. */
        val sortKey: String,
        /** Kotlin `simpleName`, used in diagnostics. */
        val simpleName: String,
        val methods: List<SchedulerMethod>,
    )

    data class SchedulerMethod(
        /** Kotlin function name (what `KFunction.name` reports). */
        val name: String,
        /** JVM identity of the method (declaring class in internal form), used for delegation-target suppression. */
        val ref: SchedulerBytecode.MethodRef?,
        val isPrivate: Boolean,
        /** Whether the bytecode proof accepted the method (meaningless for private candidates). */
        val accepted: Boolean,
        /** Methods visited while proving an accepted candidate; a private helper in this set is not a rejection. */
        val visited: List<SchedulerBytecode.MethodRef>,
        /** Index into the generated sites, or [PlanFormat.NO_CALL_SITE] when the method must be invoked reflectively. */
        val site: Int,
        /** Whether the function is `suspend` (meaningful with a direct [site]). */
        val suspend: Boolean = false,
        /** The parameters a direct [site] resolves from the container, in order. */
        val parameters: List<Parameter> = emptyList(),
    )

    data class Parameter(val type: String, val name: String?, val qualifier: String?, val nullable: Boolean)

    fun encode(): ByteArray = ByteArrayOutputStream().also { bytes ->
        DataOutputStream(bytes).use { out ->
            out.writeInt(VERSION)
            out.writeNullable(sitesClass)
            out.writeInt(services.size)
            for (service in services) {
                out.writeUTF(service.type)
                out.writeUTF(service.sortKey)
                out.writeUTF(service.simpleName)
                out.writeInt(service.methods.size)
                for (method in service.methods) {
                    out.writeUTF(method.name)
                    out.writeBoolean(method.ref != null)
                    method.ref?.let { ref -> out.writeRef(ref) }
                    out.writeBoolean(method.isPrivate)
                    out.writeBoolean(method.accepted)
                    out.writeInt(method.visited.size)
                    method.visited.forEach { ref -> out.writeRef(ref) }
                    out.writeInt(method.site)
                    out.writeBoolean(method.suspend)
                    out.writeInt(method.parameters.size)
                    for (parameter in method.parameters) {
                        out.writeUTF(parameter.type)
                        out.writeNullable(parameter.name)
                        out.writeNullable(parameter.qualifier)
                        out.writeBoolean(parameter.nullable)
                    }
                }
            }
        }
    }.toByteArray()

    companion object {
        const val ID = "scheduler"
        private const val VERSION = 2

        fun decode(bytes: ByteArray): SchedulerSection = DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            val version = input.readInt()
            require(version == VERSION) { "scheduler plan section version $version, expected $VERSION" }
            val sites = input.readNullable()
            SchedulerSection(sites, List(input.readInt()) {
                SchedulerService(input.readUTF(), input.readUTF(), input.readUTF(), List(input.readInt()) {
                    SchedulerMethod(
                        input.readUTF(), if (input.readBoolean()) input.readRef() else null,
                        input.readBoolean(), input.readBoolean(), List(input.readInt()) { input.readRef() }, input.readInt(),
                        input.readBoolean(),
                        List(input.readInt()) { Parameter(input.readUTF(), input.readNullable(), input.readNullable(), input.readBoolean()) },
                    )
                })
            })
        }

        private fun DataOutputStream.writeRef(ref: SchedulerBytecode.MethodRef) {
            writeUTF(ref.owner)
            writeUTF(ref.name)
            writeUTF(ref.descriptor)
        }

        private fun DataInputStream.readRef() = SchedulerBytecode.MethodRef(readUTF(), readUTF(), readUTF())

        private fun DataOutputStream.writeNullable(value: String?) {
            writeBoolean(value != null)
            if (value != null) writeUTF(value)
        }

        private fun DataInputStream.readNullable(): String? = if (readBoolean()) readUTF() else null
    }
}
