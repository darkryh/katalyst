package io.github.darkryh.katalyst.aot

import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.MethodNode
import org.w3c.dom.Element
import java.io.InputStream
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Logback creates the components that `logback.xml` names by reflection and fills them through their setters. This walks
 * the packaged file the way Logback does, so that an image holds those members and no others. A class name or a file that
 * Logback computes at run time cannot be followed.
 */
internal class LogbackReflection(
    private val files: ClassFiles,
    private val reflection: NativeReflection,
    private val open: (String) -> InputStream?,
) {
    private val imports = mutableMapOf<String, String>()
    private val visited = mutableSetOf<String>()

    fun register() {
        // SLF4J needs the provider before Logback can reach the XML configurator. A service
        // descriptor alone does not make the provider reflectively instantiable in an image.
        if (files.facts(PROVIDER) != null) {
            reflection.method(PROVIDER, "<init>", "()V", condition = "")
            reflection.resource("META-INF/services/org.slf4j.spi.SLF4JServiceProvider", "org.slf4j.LoggerFactory")
            for (type in listOf("ch.qos.logback.classic.util.DefaultJoranConfigurator", "ch.qos.logback.classic.BasicConfigurator")) {
                if (files.facts(type) != null) reflection.method(type, "<init>", "()V", "ch.qos.logback.classic.util.ContextInitializer")
            }
        }
        if (files.facts(CONFIGURATOR) == null) return
        // The first resource lookup precedes construction of GenericXMLConfigurator. Strict
        // images also need the negative lookups when one or both files are absent.
        val configurations = listOf("logback-test.xml", "logback.xml")
        configurations.forEach { reflection.resource(it, LOADER) }
        configurations.firstOrNull { open(it)?.close() != null }?.let(::document)
    }

    private fun document(resource: String) {
        if (!visited.add(resource)) return
        val input = open(resource) ?: return
        reflection.resource(resource, LOADER)
        val root = input.use {
            val factory = DocumentBuilderFactory.newInstance()
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
            // Logback reports a broken file itself when the application starts.
            runCatching { factory.newDocumentBuilder().apply { setErrorHandler(null) }.parse(it) }.getOrNull() ?: return
        }
        element(root.documentElement, null)
    }

    /** [owner] is the component that the parent element stands for, if any. */
    private fun element(element: Element, owner: String?) {
        val tag = element.tagName
        val named = (element.attribute("class") ?: element.attribute("converterClass"))?.let { imports[it] ?: it }
        if (tag == "import" && named != null) {
            imports[named.substringAfterLast('.')] = named
            return
        }
        if (tag == "include" || tag == "property" || tag == "variable") {
            val resource = element.attribute("resource")
            if (resource != null && tag == "include") document(resource)
            else if (resource != null) reflection.resource(resource, LOADER)
        }
        // ConsoleAppender chooses the stream at runtime and invokes AnsiConsole.out/err by name.
        if (tag.equals("withJansi", ignoreCase = true) && owner != null &&
            !element.textContent.trim().equals("false", ignoreCase = true) &&
            (owner == CONSOLE || CONSOLE in files.ancestors(owner))
        ) {
            files.facts(JANSI)?.methods.orEmpty()
                .filter { it.name == "out" || it.name == "err" }
                .filter { it.access and Opcodes.ACC_STATIC != 0 && Type.getArgumentTypes(it.desc).isEmpty() }
                .forEach { reflection.method(JANSI, it.name, it.desc, CONSOLE) }
        }
        val component = named?.takeIf { files.facts(it) != null } ?: owner?.let { default(it, tag) }
        if (owner != null) accessors(owner, tag).forEach { (type, method) -> accessor(type, method) }
        if (component != null) {
            constructor(component)
            accessors(component, "parent").forEach { (type, method) -> accessor(type, method) }
        }
        val children = element.childNodes
        for (index in 0 until children.length) (children.item(index) as? Element)?.let { element(it, component) }
    }

    private fun constructor(type: String) {
        if (files.facts(type)!!.methods.any { it.name == "<init>" && it.desc == "()V" }) {
            reflection.method(type, "<init>", "()V", CONFIGURATOR)
        } else reflection.type(type, CONFIGURATOR)
    }

    private fun accessor(owner: String, method: MethodNode) {
        reflection.method(owner, method.name, method.desc, CONFIGURATOR)
        // Logback converts text through a static valueOf(String) when the parameter type has one.
        val type = parameter(method)
        files.facts(type)?.methods.orEmpty()
            .filter { it.name == "valueOf" && it.desc.startsWith("(Ljava/lang/String;)") && it.access and Opcodes.ACC_STATIC != 0 }
            .forEach { reflection.method(type, it.name, it.desc, CONFIGURATOR) }
        if (Type.getArgumentTypes(method.desc).single().sort == Type.OBJECT) reflection.type(type, CONFIGURATOR)
    }

    /** The public `setX` and `addX` methods of a component, with the class that declares each of them. */
    private fun accessors(component: String, property: String): List<Pair<String, MethodNode>> =
        (listOf(component) + files.ancestors(component)).flatMap { type ->
            files.facts(type)?.methods.orEmpty().filter { method ->
                method.access and Opcodes.ACC_PUBLIC != 0 && method.access and HIDDEN == 0 &&
                    (method.name.startsWith("set") || method.name.startsWith("add")) &&
                    method.name.drop(3).replaceFirstChar(Char::lowercase) == property.replaceFirstChar(Char::lowercase) &&
                    Type.getArgumentTypes(method.desc).size == 1
            }.map { type to it }
        }

    /** The component Logback creates for a nested element without a class. */
    private fun default(owner: String, tag: String): String? {
        val parents = files.ancestors(owner) + owner
        if (APPENDER in parents || UNSYNCHRONIZED_APPENDER in parents) DEFAULTS[tag]?.let { return it }
        val (_, method) = accessors(owner, tag).let { found -> found.firstOrNull { it.second.name.startsWith("add") } ?: found.firstOrNull() }
            ?: return null
        val annotated = method.visibleAnnotations.orEmpty().firstOrNull { it.desc == DEFAULT_CLASS }
        if (annotated != null) return (annotated.values[1] as Type).className
        val type = parameter(method)
        val node = files.facts(type) ?: return null
        val component = node.access and (Opcodes.ACC_INTERFACE or Opcodes.ACC_ABSTRACT or Opcodes.ACC_ENUM) == 0 &&
            !type.startsWith("java.") && node.methods.any { it.name == "<init>" && it.desc == "()V" }
        return type.takeIf { component }
    }

    private fun parameter(method: MethodNode) = Type.getArgumentTypes(method.desc).single().className

    private fun Element.attribute(name: String) = getAttribute(name).trim().ifEmpty { null }

    private companion object {
        const val CONSOLE = "ch.qos.logback.core.ConsoleAppender"
        const val JANSI = "org.fusesource.jansi.AnsiConsole"
        const val LOADER = "ch.qos.logback.core.util.Loader"
        const val PROVIDER = "ch.qos.logback.classic.spi.LogbackServiceProvider"
        const val CONFIGURATOR = "ch.qos.logback.core.joran.GenericXMLConfigurator"
        const val APPENDER = "ch.qos.logback.core.AppenderBase"
        const val UNSYNCHRONIZED_APPENDER = "ch.qos.logback.core.UnsynchronizedAppenderBase"
        const val DEFAULT_CLASS = "Lch/qos/logback/core/joran/spi/DefaultClass;"
        const val HIDDEN = Opcodes.ACC_STATIC or Opcodes.ACC_BRIDGE or Opcodes.ACC_ABSTRACT
        val DEFAULTS = mapOf(
            "encoder" to "ch.qos.logback.classic.encoder.PatternLayoutEncoder",
            "layout" to "ch.qos.logback.classic.PatternLayout",
        )
    }
}
