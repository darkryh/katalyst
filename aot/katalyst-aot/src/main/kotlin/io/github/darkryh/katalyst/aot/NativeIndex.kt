package io.github.darkryh.katalyst.aot

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.FieldVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.HexFormat

/** Annotation postings identify candidate owners. Only those owners need member descriptors. */
internal class NativeIndex {
    class Header(val access: Int, val parents: List<String>, val origin: File)

    val classes = HashMap<String, Header>()
    val annotations = HashMap<String, MutableList<String>>()
    val functions = HashMap<String, MutableList<String>>()
    val fields = HashMap<String, MutableList<String>>()
    val libraries = ArrayList<String>()
    val shadowed = HashMap<String, MutableList<String>>()

    private val children by lazy {
        val map = HashMap<String, MutableList<String>>()
        for ((name, header) in classes) for (parent in header.parents) map.getOrPut(parent) { ArrayList() }.add(name)
        map
    }

    fun descendants(root: String): Set<String> = traverse(root) { children[it] }

    fun ancestors(root: String): Set<String> = traverse(root) { classes[it]?.parents }

    private fun traverse(root: String, edges: (String) -> List<String>?): Set<String> {
        val visited = linkedSetOf(root)
        val pending = ArrayDeque<String>()
        pending.add(root)
        while (pending.isNotEmpty()) {
            for (next in edges(pending.removeFirst()).orEmpty()) if (visited.add(next)) pending.add(next)
        }
        visited.remove(root)
        return visited
    }

    fun add(files: ClassFiles, entry: File, cache: File, version: Int, hash: ByteArray) {
        val index = cache.resolve("v3-$version-${HexFormat.of().formatHex(hash)}")
        if (!index.isFile) {
            val tmp = Files.createTempFile(cache.toPath(), "index", ".tmp")
            try {
                DataOutputStream(Files.newOutputStream(tmp).buffered()).use { output ->
                    write(files, entry, output)
                }
                Files.move(tmp, index.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(tmp)
            }
        }
        DataInputStream(index.inputStream().buffered()).use { input -> read(input, entry) }
    }

    private fun read(input: DataInputStream, entry: File) {
        val symbols = ArrayList<String>()
        fun symbol(): String {
            val id = input.readInt()
            if (id == symbols.size) symbols.add(input.readUTF())
            return symbols[id]
        }
        fun postings(map: MutableMap<String, MutableList<String>>, name: String, first: Boolean) {
            repeat(input.readUnsignedShort()) {
                val annotation = symbol()
                if (first) map.getOrPut(annotation) { ArrayList() }.add(name)
            }
        }
        repeat(input.readInt()) {
            val name = input.readUTF()
            val flags = input.readInt()
            val parents = List(input.readUnsignedShort()) { symbol() }
            val first = classes.putIfAbsent(name, Header(flags, parents, entry)) == null
            if (!first) shadowed.getOrPut(name) { ArrayList() }.add(entry.name)
            postings(annotations, name, first)
            postings(functions, name, first)
            postings(fields, name, first)
            val serializable = input.readBoolean()
            if (first) {
                if (serializable) libraries += name
                val parent = parents.firstOrNull { it in ROOTS }
                    ?: parents.firstOrNull()?.takeUnless { it.startsWith("java.") || it.startsWith("kotlin.") }
                if (parent != null) libraries += "$name $parent"
            }
        }
    }

    private fun write(files: ClassFiles, entry: File, output: DataOutputStream) {
        val symbols = HashMap<String, Int>()
        fun group(names: Collection<String>) {
            output.writeShort(names.size)
            for (name in names) {
                val id = symbols[name]
                if (id == null) {
                    output.writeInt(symbols.size)
                    output.writeUTF(name)
                    symbols[name] = symbols.size
                } else output.writeInt(id)
            }
        }
        val visitor = HeaderVisitor()
        val names = files.names(entry) { true }.toList()
        output.writeInt(names.size)
        for (name in names) {
            val reader = ClassReader(files.entryBytes(entry, name))
            visitor.reset()
            reader.accept(visitor, ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
            output.writeUTF(name)
            output.writeInt(reader.access)
            group((listOfNotNull(reader.superName) + reader.interfaces).map(String::binaryName))
            group(visitor.types)
            group(visitor.functions)
            group(visitor.fields)
            output.writeBoolean(visitor.serializable)
        }
    }
}

private class HeaderVisitor : ClassVisitor(Opcodes.ASM9) {
    val types = hashSetOf<String>()
    val functions = hashSetOf<String>()
    val fields = hashSetOf<String>()
    var serializable = false
    fun reset() {
        types.clear()
        fields.clear()
        functions.clear()
        serializable = false
    }

    private fun String.annotationName() = substring(1, length - 1).binaryName()

    override fun visitAnnotation(descriptor: String, visible: Boolean): Nothing? {
        if (descriptor == SERIALIZABLE) serializable = true
        types.add(descriptor.annotationName())
        return null
    }

    private val method = object : MethodVisitor(Opcodes.ASM9) {
        override fun visitAnnotation(descriptor: String, visible: Boolean): Nothing? {
            functions.add(descriptor.annotationName())
            return null
        }
    }
    private val field = object : FieldVisitor(Opcodes.ASM9) {
        override fun visitAnnotation(descriptor: String, visible: Boolean): Nothing? {
            fields.add(descriptor.annotationName())
            return null
        }
    }
    override fun visitMethod(access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<out String>?): MethodVisitor = method
    override fun visitField(access: Int, name: String, descriptor: String, signature: String?, value: Any?): FieldVisitor = field
}
