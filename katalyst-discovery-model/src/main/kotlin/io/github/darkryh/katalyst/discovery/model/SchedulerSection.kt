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
    /** Binary name of the generated dispatch class, or null when the section has no accepted methods. */
    val sitesClass: String?,
    val services: List<SchedulerService>,
    val coverageRoots: List<String> = emptyList(),
    val additionalCoverage: List<String> = emptyList(),
) {
    data class SchedulerService(
        /** Binary name of the concrete service class. */
        val type: String,
        /** Kotlin `qualifiedName` (or `simpleName`): the primary ordering key of candidates. */
        val sortKey: String,
        /** Kotlin `simpleName`, used in diagnostics ("null" for anonymous classes). */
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
        /** Index into the generated sites, or [PlanFormat.NO_CALL_SITE] for a rejected method. */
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
            out.writeInt(coverageRoots.size)
            coverageRoots.forEach(out::writeUTF)
            out.writeInt(additionalCoverage.size)
            additionalCoverage.forEach(out::writeUTF)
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
        private const val VERSION = 3
        private const val MAX_BYTES = 16 * 1024 * 1024
        private const val MAX_RECORDS = 500_000
        const val MAX_SITES = 65_536

        /** Decodes the bounded scheduler payload and checks its references before any job can run. */
        fun decode(bytes: ByteArray): SchedulerSection {
            require(bytes.size <= MAX_BYTES) { "scheduler plan section exceeds $MAX_BYTES bytes" }
            return DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                val version = input.readInt()
                require(version == VERSION) { "scheduler plan section version $version, expected $VERSION" }
                val sites = input.readNullable()
                val reader = SectionReader(input)
                val roots = List(reader.count("coverage roots", 2)) { input.readUTF() }
                val additional = List(reader.count("additional coverage", 2)) { input.readUTF() }
                val services = List(reader.count("services", 10)) {
                    val type = input.readUTF()
                    val sortKey = input.readUTF()
                    val simpleName = input.readUTF()
                    val methods = List(reader.count("methods of $type", 18)) {
                        SchedulerMethod(
                            input.readUTF(), if (input.readBoolean()) input.readRef() else null,
                            input.readBoolean(), input.readBoolean(), List(reader.count("visited methods", 6)) { input.readRef() },
                            input.readInt(), input.readBoolean(),
                            List(reader.count("method parameters", 5, 255)) {
                                Parameter(input.readUTF(), input.readNullable(), input.readNullable(), input.readBoolean())
                            },
                        )
                    }
                    SchedulerService(type, sortKey, simpleName, methods)
                }
                require(input.read() == -1) { "scheduler plan section has trailing bytes" }
                SchedulerSection(sites, services, roots, additional).also { it.validate() }
            }
        }

        private class SectionReader(private val input: DataInputStream) {
            private var remaining = MAX_RECORDS

            fun count(label: String, minimumBytes: Int, max: Int = MAX_RECORDS): Int {
                val count = input.readInt()
                require(count in 0..minOf(max, remaining, input.available() / minimumBytes)) {
                    "invalid scheduler plan $label count $count"
                }
                remaining -= count
                return count
            }
        }

        private fun binaryName(value: String): Boolean = value.isNotBlank() &&
            value.none { it in "/;[" || it.isISOControl() } && value.split('.').none(String::isEmpty)

        private fun validRef(ref: SchedulerBytecode.MethodRef): Boolean =
            binaryName(ref.owner.replace('/', '.')) && '.' !in ref.owner && ref.name.isNotEmpty() &&
                runCatching {
                    val args = org.objectweb.asm.Type.getArgumentTypes(ref.descriptor)
                    val result = org.objectweb.asm.Type.getReturnType(ref.descriptor)
                    org.objectweb.asm.Type.getMethodDescriptor(result, *args) == ref.descriptor &&
                        args.none { it.sort == org.objectweb.asm.Type.VOID || it.sort == org.objectweb.asm.Type.METHOD }
                }.getOrDefault(false)

        private fun SchedulerSection.validate() {
            require(coverageRoots.all(::binaryName) && coverageRoots.distinct().size == coverageRoots.size &&
                additionalCoverage.all(::binaryName) && additionalCoverage.distinct().size == additionalCoverage.size
            ) { "invalid scheduler plan coverage" }
            val types = hashSetOf<String>()
            val indices = hashSetOf<Int>()
            for (service in services) {
                require(binaryName(service.type) && types.add(service.type)) {
                    "invalid or duplicate scheduler service ${service.type}"
                }
                val methods = hashSetOf<SchedulerBytecode.MethodRef>()
                for (method in service.methods) {
                    val ref = method.ref
                    require(method.name.isNotEmpty() &&
                        (ref == null || (validRef(ref) && methods.add(ref))) &&
                        method.visited.all(::validRef) && method.visited.distinct().size == method.visited.size
                    ) { "invalid or duplicate scheduler method ${service.type}.${method.name}" }
                    if (method.accepted) {
                        require(!method.isPrivate && ref != null && method.site in 0 until MAX_SITES && indices.add(method.site)) {
                            "invalid or duplicate scheduler call site ${method.site} for ${service.type}.${method.name}"
                        }
                        require(method.parameters.all { it.type.isNotBlank() && it.type.none(Char::isISOControl) }) {
                            "invalid scheduler parameters for ${service.type}.${method.name}"
                        }
                    } else {
                        require(method.site == PlanFormat.NO_CALL_SITE && method.parameters.isEmpty()) {
                            "rejected scheduler method ${service.type}.${method.name} has invocation data"
                        }
                    }
                }
            }
            require((indices.isEmpty() && sitesClass == null) ||
                (indices.isNotEmpty() && sitesClass != null && binaryName(sitesClass) && indices.max() == indices.size - 1)
            ) { "scheduler dispatch class and call site indices disagree" }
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
