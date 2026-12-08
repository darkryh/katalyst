package io.github.darkryh.katalyst.discovery.model

import java.io.DataInputStream
import java.io.DataOutputStream

/** Names-only, versioned interchange between the build linker and runtime bootstrap. */
data class PlanData(
    val roots: List<String>,
    val javaVersion: Int,
    val classpath: ClasspathSeal,
    val categories: Map<String, List<String>>,
    val components: List<PlanComponent>,
    val order: List<String>,
    val tables: List<String>,
    val configs: List<String>,
    val routes: List<PlanRoute>,
)

data class PlanComponent(
    val name: String,
    val aliases: List<String>,
    val analyzerAliases: List<String>,
    val multiBindings: List<String>,
    val graph: Boolean,
    val instantiable: Boolean,
    val dependencies: List<PlanDependency>,
    val constructorDescriptor: String?,
    val factory: String?,
    val fallback: String?,
)

data class PlanDependency(
    val type: String,
    val name: String?,
    val qualifier: String?,
    val optional: Boolean,
    val nullable: Boolean,
    val open: Boolean,
    val property: Boolean = false,
)

data class PlanRoute(
    val owner: String,
    val name: String,
    val descriptor: String,
    val order: Int,
    val applicationReceiver: Boolean,
    val installer: String?,
)

/** Compact startup descriptor. The human/IDE-readable graph is generated separately. */
object PlanFormat {
    const val VERSION = 1
    const val RESOURCE = "META-INF/katalyst/boot-plan.bin"
    const val GENERATED_PACKAGE = "io.github.darkryh.katalyst.aot.generated"

    fun write(output: DataOutputStream, plan: PlanData): Unit = with(output) {
        writeInt(VERSION)
        writeStrings(plan.roots)
        writeInt(plan.javaVersion)
        writeUTF(plan.classpath.application)
        writeStrings(plan.classpath.dependencies)
        writeList(plan.categories.entries.toList()) { (key, value) ->
            writeUTF(key)
            writeStrings(value)
        }
        writeList(plan.components) { component ->
            writeUTF(component.name)
            writeStrings(component.aliases)
            writeStrings(component.analyzerAliases)
            writeStrings(component.multiBindings)
            writeBoolean(component.graph)
            writeBoolean(component.instantiable)
            writeList(component.dependencies) { dependency ->
                writeUTF(dependency.type)
                writeNullable(dependency.name)
                writeNullable(dependency.qualifier)
                writeBoolean(dependency.optional)
                writeBoolean(dependency.nullable)
                writeBoolean(dependency.open)
                writeBoolean(dependency.property)
            }
            writeNullable(component.constructorDescriptor)
            writeNullable(component.factory)
            writeNullable(component.fallback)
        }
        writeStrings(plan.order)
        writeStrings(plan.tables)
        writeStrings(plan.configs)
        writeList(plan.routes) { route ->
            writeUTF(route.owner)
            writeUTF(route.name)
            writeUTF(route.descriptor)
            writeInt(route.order)
            writeBoolean(route.applicationReceiver)
            writeNullable(route.installer)
        }
    }

    fun read(input: DataInputStream): PlanData = with(input) {
        val version = readInt()
        require(version == VERSION) { "plan SPI version $version, expected $VERSION" }
        PlanData(
            roots = readStrings(),
            javaVersion = readInt(),
            classpath = ClasspathSeal(readUTF(), readStrings()),
            categories = readList { readUTF() to readStrings() }.toMap(),
            components = readList {
                PlanComponent(
                    readUTF(), readStrings(), readStrings(), readStrings(), readBoolean(), readBoolean(),
                    readList {
                        PlanDependency(readUTF(), readNullable(), readNullable(), readBoolean(), readBoolean(),
                            readBoolean(), readBoolean())
                    },
                    readNullable(), readNullable(), readNullable(),
                )
            },
            order = readStrings(),
            tables = readStrings(),
            configs = readStrings(),
            routes = readList { PlanRoute(readUTF(), readUTF(), readUTF(), readInt(), readBoolean(), readNullable()) },
        )
    }

    private inline fun <T> DataOutputStream.writeList(values: List<T>, write: (T) -> Unit) {
        writeInt(values.size)
        values.forEach(write)
    }

    private inline fun <T> DataInputStream.readList(read: () -> T): List<T> {
        val count = readInt()
        require(count in 0..1_000_000) { "Invalid plan record count: $count" }
        return List(count) { read() }
    }

    private fun DataOutputStream.writeStrings(values: List<String>) = writeList(values, ::writeUTF)
    private fun DataInputStream.readStrings() = readList(::readUTF)
    private fun DataOutputStream.writeNullable(value: String?) {
        writeBoolean(value != null)
        if (value != null) writeUTF(value)
    }
    private fun DataInputStream.readNullable(): String? = if (readBoolean()) readUTF() else null
}
