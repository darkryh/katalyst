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
    /** Per entry of [configs]: index into the generated config-binder table, or [PlanFormat.NO_CALL_SITE] (bind via `ConfigBinder`). */
    val configBinders: List<Int> = configs.map { PlanFormat.NO_CALL_SITE },
    /** Opaque sections written by build-side contributors, keyed by section id and read by the optional module that owns them. */
    val sections: Map<String, ByteArray> = emptyMap(),
    /** JVM entry-point class for a production launch. */
    val mainClass: String? = null,
    /** A test plan carries coverage facts and must be linked for the selected test roots. */
    val testPlan: Boolean = false,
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
    /** Index into the generated call-site table, or [PlanFormat.NO_CALL_SITE] when construction is reflective. */
    val factory: Int,
    val fallback: String?,
    /** Whether the class (or an ancestor) may declare a well-known injectable property; superset of the runtime scan. */
    val injectProperties: Boolean,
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
    /** Index into the generated call-site table, or [PlanFormat.NO_CALL_SITE] for a reflective route. */
    val installer: Int,
)

/** Compact startup descriptor. The human/IDE-readable graph is generated separately. */
object PlanFormat {
    const val VERSION = 5
    const val NO_CALL_SITE = -1
    const val RESOURCE = "META-INF/katalyst/boot-plan.bin"
    const val GENERATED_PACKAGE = "io.github.darkryh.katalyst.aot.generated"
    /** The single generated class holding every direct constructor and route call site. */
    const val CALL_SITES = "$GENERATED_PACKAGE.KatalystCallSites"
    /** The generated class binding configuration types directly (only written when at least one type qualifies). */
    const val CONFIG_BINDERS = "$GENERATED_PACKAGE.KatalystConfigBinders"
    /** Simple-name prefix of generated same-package access helpers (non-public component classes). */
    const val ACCESS_HELPER_PREFIX = "KatalystAotAccess\$"

    fun write(output: DataOutputStream, plan: PlanData): Unit = with(output) {
        writeInt(VERSION)
        writeNullable(plan.mainClass)
        writeBoolean(plan.testPlan)
        writeStrings(plan.roots)
        writeInt(plan.javaVersion)
        writeUTF(plan.classpath.application)
        writeStrings(plan.classpath.dependencies)
        writeUTF(plan.classpath.archive)
        writeUTF(plan.classpath.archiveNote)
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
            writeInt(component.factory)
            writeNullable(component.fallback)
            writeBoolean(component.injectProperties)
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
            writeInt(route.installer)
        }
        writeList(plan.configBinders) { writeInt(it) }
        writeList(plan.sections.entries.toList()) { (key, value) ->
            writeUTF(key)
            writeInt(value.size)
            write(value)
        }
    }

    fun read(input: DataInputStream): PlanData = with(input) {
        val version = readInt()
        require(version == VERSION) { "plan SPI version $version, expected $VERSION" }
        val mainClass = readNullable()
        val testPlan = readBoolean()
        PlanData(
            roots = readStrings(),
            javaVersion = readInt(),
            classpath = ClasspathSeal(readUTF(), readStrings(), readUTF(), readUTF()),
            categories = readList { readUTF() to readStrings() }.toMap(),
            components = readList {
                PlanComponent(
                    readUTF(), readStrings(), readStrings(), readStrings(), readBoolean(), readBoolean(),
                    readList {
                        PlanDependency(readUTF(), readNullable(), readNullable(), readBoolean(), readBoolean(),
                            readBoolean(), readBoolean())
                    },
                    readNullable(), readInt(), readNullable(), readBoolean(),
                )
            },
            order = readStrings(),
            tables = readStrings(),
            configs = readStrings(),
            routes = readList { PlanRoute(readUTF(), readUTF(), readUTF(), readInt(), readBoolean(), readInt()) },
            configBinders = readList { readInt() },
            sections = readList {
                val id = readUTF()
                val size = readInt()
                require(size in 0..64_000_000) { "Invalid plan section size: $size" }
                id to ByteArray(size).also(::readFully)
            }.toMap(),
            mainClass = mainClass,
            testPlan = testPlan,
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
