package io.github.darkryh.katalyst.aot.spi

import org.objectweb.asm.tree.ClassNode
import kotlin.metadata.KmClass

/**
 * Build-side half of an optional module. The optional module's runtime artifact carries a descriptor
 * (`META-INF/katalyst/aot-contributor.properties`) naming this contributor's companion artifact; the Katalyst Gradle
 * plugin resolves the companion into an isolated build configuration and runs it in a worker class loader that
 * only shares this SPI, ASM and Kotlin metadata with the plugin. Nothing here ever reaches the application's runtime
 * classpath, and core never references an optional module.
 *
 * A contributor reads class files only (never loads application classes) and returns an opaque plan section (plus
 * generated classes) that the same optional module consumes at boot.
 */
interface AotContributor {
    /** The plan section id; the runtime half asks the plan for the section with the same id. */
    val id: String

    /** Computes the section, or null when the application has nothing for this module. */
    fun contribute(context: AotContext): AotContribution?

    companion object {
        /** Version of this SPI; descriptors state the version their companion was built against. */
        const val VERSION: Int = 1
    }
}

/** The linked application as seen by contributors: every query is answered from class files. */
interface AotContext {
    /** The detected `scanPackages` roots the plan is linked for. */
    val roots: List<String>

    /** Component classes (binary names) per plan category id, in plan order (`"services"`, `"components"`, ...). */
    val categories: Map<String, List<String>>

    /** Class file facts (members, annotations; method bodies only for file facades), or null when the class is not on the runtime classpath. */
    fun classNode(name: String): ClassNode?

    /** Raw class file bytes for [name] (binary name), or null. */
    fun classBytes(name: String): ByteArray?

    /** Every transitive supertype of [name] (binary names), nearest first. */
    fun ancestors(name: String): Set<String>

    /** The Kotlin class metadata of [name], or null for Java and synthetic classes. */
    fun kotlinClass(name: String): KmClass?
}

/** Additional class-file coverage for manually bound services in the application's own outputs. */
interface AotApplicationContext : AotContext {
    /** Binary names of concrete application classes implementing the given marker. */
    fun applicationImplementations(marker: String): List<String>
}

/**
 * What a contributor produces: the opaque [section] stored in the plan and the generated classes (internal names
 * mapped to class bytes) written next to the plan.
 */
class AotContribution(val section: ByteArray, val classes: Map<String, ByteArray> = emptyMap())
