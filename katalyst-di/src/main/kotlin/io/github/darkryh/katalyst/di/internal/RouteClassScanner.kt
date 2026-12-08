package io.github.darkryh.katalyst.di.internal

import io.github.darkryh.katalyst.conventions.KatalystConventions
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type

/**
 * What one pass over a `*Kt` class file found.
 *
 * @property hasRouteShapedMethod true when at least one method could be a route function by its
 *   bytecode shape alone (static, first parameter an object type, `void`/`Unit` return). Only
 *   such classes are worth loading for the reflective checks.
 * @property dslCallsByMethod Katalyst DSL calls per route-shaped method, keyed `name + descriptor`.
 */
internal class RouteClassScan(
    val hasRouteShapedMethod: Boolean,
    val dslCallsByMethod: Map<String, Set<String>>,
)

/**
 * Reads a class file ONCE with ASM and collects, for every route-shaped method in it, the
 * Katalyst DSL calls it makes. This replaces re-reading and re-parsing the whole class file for
 * each candidate method.
 *
 * The shape test is deliberately a superset of the reflective checks that follow (it cannot see
 * whether the first parameter is assignable to `Route`/`Application`), so a class it rejects can
 * never contain a route function.
 */
internal object RouteClassScanner {

    private val dslOwners = KatalystConventions.dslOwnerInternalNames
    private val dslMethods = KatalystConventions.dslMethodNames

    /**
     * Scans the class file named [typeName] through [loader]'s resources. Returns null when the
     * class file cannot be read, so the caller can fall back to the load-and-reflect path.
     */
    fun scan(typeName: String, loader: ClassLoader?): RouteClassScan? {
        val resource = typeName.replace('.', '/') + ".class"
        return try {
            val stream = (loader ?: ClassLoader.getSystemClassLoader()).getResourceAsStream(resource) ?: return null
            stream.use { scan(ClassReader(it)) }
        } catch (_: Exception) {
            null
        }
    }

    internal fun scan(reader: ClassReader): RouteClassScan {
        val calls = HashMap<String, MutableSet<String>>()
        reader.accept(object : ClassVisitor(Opcodes.ASM9) {
            override fun visitMethod(
                access: Int,
                name: String,
                descriptor: String,
                signature: String?,
                exceptions: Array<out String>?,
            ): MethodVisitor? {
                if (!isRouteShaped(access, descriptor)) return null
                val found = calls.getOrPut(name + descriptor) { linkedSetOf() }
                return object : MethodVisitor(Opcodes.ASM9) {
                    override fun visitMethodInsn(
                        opcode: Int,
                        owner: String,
                        name: String,
                        descriptor: String,
                        isInterface: Boolean,
                    ) {
                        if (owner in dslOwners && name in dslMethods) found += name
                    }
                }
            }
        }, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
        return RouteClassScan(calls.isNotEmpty(), calls)
    }

    private fun isRouteShaped(access: Int, descriptor: String): Boolean {
        if (access and Opcodes.ACC_STATIC == 0) return false
        val args = Type.getArgumentTypes(descriptor)
        if (args.isEmpty()) return false
        // A primitive or array first parameter can never be assignable to Route/Application.
        if (args[0].sort != Type.OBJECT) return false
        val returnType = Type.getReturnType(descriptor)
        return returnType.sort == Type.VOID || (returnType.sort == Type.OBJECT && returnType.internalName == "kotlin/Unit")
    }
}
