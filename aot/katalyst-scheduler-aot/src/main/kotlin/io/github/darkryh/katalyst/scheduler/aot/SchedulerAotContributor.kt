package io.github.darkryh.katalyst.scheduler.aot

import io.github.darkryh.katalyst.aot.spi.AotApplicationContext
import io.github.darkryh.katalyst.aot.spi.AotContext
import io.github.darkryh.katalyst.aot.spi.AotContribution
import io.github.darkryh.katalyst.aot.spi.AotContributor
import io.github.darkryh.katalyst.aot.spi.KotlinFacts
import io.github.darkryh.katalyst.aot.spi.binaryName
import io.github.darkryh.katalyst.aot.spi.boxedName
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import io.github.darkryh.katalyst.discovery.model.SchedulerBytecode
import io.github.darkryh.katalyst.discovery.model.SchedulerBytecode.MethodRef
import io.github.darkryh.katalyst.discovery.model.SchedulerSection
import io.github.darkryh.katalyst.discovery.model.SchedulerSection.SchedulerMethod
import io.github.darkryh.katalyst.discovery.model.SchedulerSection.SchedulerService
import org.objectweb.asm.ClassReader
import org.objectweb.asm.Opcodes.*
import org.objectweb.asm.Type
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import kotlin.metadata.KmClass
import kotlin.metadata.KmFunction
import kotlin.metadata.declaresDefaultValue
import kotlin.metadata.isNullable
import kotlin.metadata.isSuspend
import kotlin.metadata.jvm.JvmMethodSignature
import kotlin.metadata.jvm.getterSignature
import kotlin.metadata.jvm.setterSignature
import kotlin.metadata.jvm.signature

private const val HANDLE = "io.github.darkryh.katalyst.scheduler.job.SchedulerJobHandle"
private const val SERVICE = "io.github.darkryh.katalyst.core.component.Service"
private const val CONTINUATION = "Lkotlin/coroutines/Continuation;"

/** Links scheduler metadata independently of DI, then writes the executable sites for accepted methods. */
class SchedulerAotContributor : AotContributor {
    override val id: String = SchedulerSection.ID

    override fun contribute(context: AotContext): AotContribution {
        val roots = context.roots.distinct().sorted()
        val discovered = context.categories["services"].orEmpty()
        val application = (context as? AotApplicationContext)?.applicationImplementations(SERVICE).orEmpty()
        val names = (discovered + application).distinct().sorted()
        val additional = application.filterNot { name -> roots.any { name.startsWith("$it.") } }.distinct().sorted()
        val analysis = Analysis(context)
        val sites = SchedulerSites()
        val rows = names.map { analysis.service(it, sites) }
        val section = SchedulerSection(SchedulerSites.CLASS.takeIf { !sites.isEmpty() }, rows, roots, additional)
        val bytes = section.encode()
        SchedulerSection.decode(bytes)
        return AotContribution(bytes, sites.finish())
    }

    private class Analysis(private val context: AotContext) {
        private val facts = HashMap<String, SchedulerBytecode.ClassFacts>()
        private val bodies = HashMap<String, ClassNode>()
        private val metadata = HashMap<String, KmClass?>()

        private fun kotlin(owner: ClassNode): KmClass? =
            if (owner.name in metadata) metadata[owner.name]
            else context.kotlinClass(owner.name.binaryName()).also { metadata[owner.name] = it }

        private fun body(name: String): ClassNode? {
            bodies[name]?.let { return it }
            val bytes = context.classBytes(name.binaryName()) ?: return null
            return ClassNode(ASM9).also {
                ClassReader(bytes).accept(it, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
                bodies[name] = it
            }
        }

        private fun classFacts(owner: String): SchedulerBytecode.ClassFacts? {
            facts[owner]?.let { return it }
            return context.classBytes(owner.binaryName())?.let(SchedulerBytecode::parse)?.also { facts[owner] = it }
        }

        fun service(name: String, sites: SchedulerSites): SchedulerService {
            val node = context.classNode(name) ?: error("Scheduler service $name has no class file")
            val chain = hierarchy(node)
            val members = chain.flatMap { owner ->
                val declaration = kotlin(owner)
                val functions = declaration?.functions.orEmpty().associateBy { it.signature }
                val properties = declaration?.properties.orEmpty().flatMapTo(hashSetOf()) {
                    listOfNotNull(it.getterSignature, it.setterSignature)
                }
                owner.methods.filter { !it.name.startsWith('<') && it.access and ACC_STATIC == 0 }.map { method ->
                    val signature = JvmMethodSignature(method.name, method.desc)
                    Member(owner, method, declaration, functions[signature], signature in properties)
                }
            }
            val byRef = members.associateBy { it.ref }
            val bridges = members.filter { it.bridge }.associateWith { bridge ->
                forwardingTarget(bridge, byRef)
            }
            val forwarders = members.filter { it.function == null && !it.bridge && kotlin(it.owner) != null }
                .mapNotNull { member ->
                    forwardingTarget(member, byRef)?.takeIf { it.owner !== member.owner && member.method.desc == it.method.desc }
                        ?.let { target -> member to target }
                }.toMap()
            val dispatch = members.filter { !it.bridge && !it.synthetic && it !in forwarders }
            val hierarchy = chain.flatMapTo(linkedSetOf()) {
                if (it.isInterface()) listOf(it.name, "${it.name}\$DefaultImpls") else listOf(it.name)
            }
            val (sortKey, simple) = classNames(node)
            val methods = dispatch.filter { member ->
                inheritedBy(member, node) &&
                    dispatch.none { overrides(it, member, node) } &&
                    bridges.none { (bridge, target) ->
                        overrides(bridge, member, node) && target != null &&
                            (target.ref != member.ref && !overrides(member, target, node))
                    }
            }.filter { returnsHandle(name, it) }
                .sortedWith(compareBy({ it.name }, { it.method.desc }, { it.owner.name }, { it.method.name }))
                .map { member ->
                    if (member.private) {
                        SchedulerMethod(member.name, member.ref, true, false, emptyList(), PlanFormat.NO_CALL_SITE)
                    } else {
                        val entry = (forwarders + bridges.filterValues { it != null }).entries.firstOrNull { (stub, target) ->
                            target == member && inheritedBy(stub, node) && stub.method.desc == member.method.desc
                        }?.key
                        val proof = if (member.method.access and ACC_ABSTRACT != 0 && entry != null) entry.ref else member.ref
                        val outcome = SchedulerBytecode.validate(proof, hierarchy) { owner ->
                            classFacts(owner) ?: unsupported(name, member, "cannot read bytecode for ${owner.binaryName()}")
                        }
                        val parameters = if (outcome.valid) {
                            val overridden = members.filter { parent ->
                                overrides(member, parent, node) || bridges.any { (bridge, target) ->
                                    target == member && overrides(bridge, parent, node)
                                }
                            }
                            val signature = "scheduler method $simple.${member.name}()"
                            invocation(name, member, overridden, signature, sites)
                        } else null
                        SchedulerMethod(
                            member.name, member.ref, false, outcome.valid, outcome.visited.toList(),
                            parameters?.site ?: PlanFormat.NO_CALL_SITE, member.function?.isSuspend == true,
                            parameters?.parameters.orEmpty(),
                        )
                    }
                }
            return SchedulerService(name, sortKey, simple, methods)
        }

        private class Member(
            val owner: ClassNode,
            val method: MethodNode,
            val metadata: KmClass?,
            val function: KmFunction?,
            val accessor: Boolean,
        ) {
            val ref = MethodRef(owner.name, method.name, method.desc)
            val name get() = function?.name ?: method.name
            val private get() = method.access and ACC_PRIVATE != 0
            val bridge get() = method.access and ACC_BRIDGE != 0
            val synthetic get() = method.access and ACC_SYNTHETIC != 0
        }

        private fun ClassNode.isInterface() = access and ACC_INTERFACE != 0
        private fun ClassNode.isPublic() = access and ACC_PUBLIC != 0

        private fun inheritedBy(member: Member, service: ClassNode): Boolean =
            member.owner.name == service.name || (!member.private &&
                (member.method.access and (ACC_PUBLIC or ACC_PROTECTED) != 0 || samePackage(member.owner, service)))

        private fun samePackage(left: ClassNode, right: ClassNode) =
            left.name.substringBeforeLast('/', "") == right.name.substringBeforeLast('/', "")

        private fun subtype(child: ClassNode, parent: ClassNode): Boolean =
            parent.name.binaryName() in context.ancestors(child.name.binaryName())

        private fun overrides(child: Member, parent: Member, service: ClassNode): Boolean =
            child.owner !== parent.owner && child.method.name == parent.method.name && child.method.desc == parent.method.desc &&
                inheritedBy(child, service) && !child.private && !parent.private &&
                (parent.method.access and (ACC_PUBLIC or ACC_PROTECTED) != 0 || samePackage(child.owner, parent.owner)) &&
                (subtype(child.owner, parent.owner) ||
                    (!child.owner.isInterface() && parent.owner.isInterface() && child.method.access and ACC_PUBLIC != 0))

        /** Uses the actual call in a bridge or compiler forwarder. An unrelated overload cannot consume an override. */
        private fun forwardingTarget(member: Member, members: Map<MethodRef, Member>): Member? {
            val method = body(member.owner.name)?.methods?.firstOrNull { it.name == member.method.name && it.desc == member.method.desc }
            return method?.instructions?.filterIsInstance<MethodInsnNode>()?.mapNotNull { insn ->
                if (insn.name != member.method.name) return@mapNotNull null
                val defaultImpl = insn.opcode == INVOKESTATIC && insn.owner.endsWith("\$DefaultImpls")
                val owner = if (defaultImpl) insn.owner.removeSuffix("\$DefaultImpls") else insn.owner
                val descriptor = if (defaultImpl) insn.desc.replaceFirst("(L$owner;", "(") else insn.desc
                val target = members[MethodRef(owner, insn.name, descriptor)] ?: return@mapNotNull null
                target.takeIf {
                    !it.bridge && it !== member && (it.owner === member.owner || subtype(member.owner, it.owner)) &&
                        (member.bridge || defaultImpl || insn.opcode == INVOKESPECIAL)
                }
            }?.distinct()?.singleOrNull()
        }

        private fun hierarchy(service: ClassNode): List<ClassNode> {
            val chain = linkedMapOf<String, ClassNode>()
            fun visit(name: String) {
                if (name == "java/lang/Object" || name in chain) return
                val owner = context.classNode(name.binaryName())
                    ?: error("Scheduler service ${service.name.binaryName()} cannot inspect hierarchy class ${name.binaryName()}")
                chain[name] = owner
                owner.superName?.let(::visit)
                owner.interfaces.sorted().forEach(::visit)
            }
            chain[service.name] = service
            service.superName?.let(::visit)
            service.interfaces.sorted().forEach(::visit)
            return chain.values.toList()
        }

        private fun classNames(node: ClassNode): Pair<String, String> {
            val name = node.name.binaryName()
            val inner = node.innerClasses.firstOrNull { it.name == node.name }
            if (inner != null && inner.innerName == null) return "" to "null"
            val simple = inner?.innerName ?: kotlin(node)?.name?.substringAfterLast('/') ?: name.substringAfterLast('.')
            if (node.outerMethod != null || (node.outerClass != null && inner?.outerName == null)) return simple to simple
            val outer = inner?.outerName?.let { context.classNode(it.binaryName()) }
            val qualified = if (outer == null) name else "${classNames(outer).first}.$simple"
            return qualified to simple
        }

        private fun returnsHandle(service: String, member: Member): Boolean {
            val returned = Type.getReturnType(member.method.desc)
            val function = member.function
            if (function != null) {
                val erased = KotlinFacts.erasedType(
                    function.returnType, function.typeParameters + member.metadata!!.typeParameters,
                    returned.takeUnless { function.isSuspend }, context::classNode,
                )
                return isHandle(erased) || (!function.isSuspend && isHandle(returned.className))
            }
            if (member.accessor) return false
            if (returned.descriptor == "Ljava/lang/Object;" &&
                Type.getArgumentTypes(member.method.desc).lastOrNull()?.descriptor == CONTINUATION
            ) unsupported(service, member, "cannot determine the result of a continuation method without Kotlin metadata")
            if (!isHandle(returned.className)) return false
            if (member.metadata != null) unsupported(service, member, "Kotlin metadata does not describe this scheduler method")
            return true
        }

        private fun isHandle(name: String): Boolean = name == HANDLE || HANDLE in context.ancestors(name)

        private class Invocation(val site: Int, val parameters: List<SchedulerSection.Parameter>)

        private fun invocation(
            service: String, member: Member, overridden: List<Member>, description: String, sites: SchedulerSites,
        ): Invocation {
            val function = member.function
            val suspend = function?.isSuspend == true
            val receiver = function?.receiverParameterType
            val values = function?.valueParameters.orEmpty()
            val jvm = Type.getArgumentTypes(member.method.desc).toList().let { if (suspend) it.dropLast(1) else it }
            val types = listOfNotNull(receiver) + values.map { it.type }
            if (function != null && types.size != jvm.size) {
                unsupported(service, member, "parameter layout includes unsupported context receivers or parameters")
            }
            val defaultsFrom = (listOf(member) + overridden).filter { owner ->
                owner.function?.valueParameters.orEmpty().any { it.declaresDefaultValue }
            }
            val defaultOwner = defaultsFrom.firstOrNull { owner ->
                defaultsFrom.all { other -> other === owner || overrides(owner, other, member.owner) ||
                    owner.function == other.function }
            } ?: defaultsFrom.singleOrNull()
            if (defaultOwner == null && defaultsFrom.isNotEmpty()) {
                unsupported(service, member, "multiple inherited Kotlin default declarations")
            }
            if (defaultOwner != null && defaultOwner.function!!.valueParameters.size != values.size) {
                unsupported(service, member, "inherited Kotlin default parameters do not match the overriding member")
            }
            val offset = if (receiver == null) 0 else 1
            val defaults = defaultOwner?.let { defaultCall(service, it) }
            val target = defaults ?: SchedulerSites.Call(member.ref, member.owner.isInterface(), false,
                member.owner.isPublic() && member.method.access and ACC_PUBLIC != 0)
            val targetArguments = Type.getArgumentTypes(target.ref.descriptor).drop(if (target.static) 1 else 0)
            val typeParameters = function?.typeParameters.orEmpty() + member.metadata?.typeParameters.orEmpty()
            val arguments = jvm.mapIndexed { index, argument ->
                val type = types.getOrNull(index)
                val dependency = type?.let { KotlinFacts.erasedType(it, typeParameters, argument, context::classNode) } ?: argument.boxedName()
                val value = values.getOrNull(index - offset)
                val name = if (index < offset) "extension receiver" else value?.name ?: member.method.parameters?.getOrNull(index)?.name
                val metadataParameter = SchedulerSection.Parameter(dependency, name, KotlinFacts.qualifier(member.method, index),
                    type?.isNullable == true)
                val maskBit = (index - offset).takeIf { defaultOwner?.function?.valueParameters?.getOrNull(it)?.declaresDefaultValue == true }
                val targetType = targetArguments[index]
                val keepBoxed = targetType.boxedName() == dependency ||
                    (targetType != argument && targetType.sort == Type.OBJECT &&
                        targetType.className in context.ancestors(dependency))
                val unboxed = if (keepBoxed || dependency == argument.boxedName()) null else {
                    val unbox = context.classNode(dependency)?.methods?.firstOrNull {
                        it.name == "unbox-impl" && it.desc == "()${argument.descriptor}"
                    }
                    when {
                        unbox != null -> argument.descriptor
                        argument.sort == Type.OBJECT || argument.sort == Type.ARRAY -> null
                        else -> unsupported(service, member, "parameter $name cannot adapt $dependency to ${argument.descriptor}")
                    }
                }
                if (unboxed != null && targetType != argument) {
                    unsupported(service, member, "inherited Kotlin default uses a different value-class representation for $name")
                }
                SchedulerSites.Argument(metadataParameter, targetType, maskBit, unboxed, accessible(dependency))
            }
            val call = target.copy(direct = target.direct && arguments.all { it.accessible } &&
                targetArguments.all { accessible(it.boxedName()) } && accessible(Type.getReturnType(target.ref.descriptor).boxedName()))
            val index = sites.add(call, suspend, arguments, description)
            return Invocation(index, arguments.map { it.parameter })
        }

        private fun defaultCall(service: String, declaration: Member): SchedulerSites.Call {
            val normal = Type.getMethodType(declaration.method.desc)
            val masks = (declaration.function!!.valueParameters.size + 31) / 32
            val name = "${declaration.method.name}\$default"
            val owners = listOfNotNull(declaration.owner, context.classNode("${declaration.owner.name.binaryName()}\$DefaultImpls"))
            val declarations = listOfNotNull(declaration.function.receiverParameterType) +
                declaration.function.valueParameters.map { it.type }
            val typeParameters = declaration.function.typeParameters + declaration.metadata!!.typeParameters
            val matches = owners.mapNotNull { owner ->
                owner.methods.singleOrNull { method ->
                    if (method.name != name || method.access and ACC_STATIC == 0) return@singleOrNull false
                    val actual = Type.getMethodType(method.desc)
                    val args = actual.argumentTypes
                    actual.returnType == normal.returnType && args.size == normal.argumentTypes.size + masks + 2 &&
                        args.first() == Type.getObjectType(declaration.owner.name) &&
                        args.last().descriptor == "Ljava/lang/Object;" &&
                        args.takeLast(masks + 1).dropLast(1).all { it == Type.INT_TYPE } &&
                        normal.argumentTypes.withIndex().all { (index, underlying) ->
                            val target = args[index + 1]
                            if (target == underlying) true else {
                                val parameter = declarations.getOrNull(index) ?: return@all false
                                val wrapper = KotlinFacts.erasedType(parameter, typeParameters, underlying, context::classNode)
                                target.className == wrapper && context.classNode(wrapper)?.methods?.any {
                                    it.name == "unbox-impl" && it.desc == "()${underlying.descriptor}"
                                } == true
                            }
                        }
                }?.let { method -> owner to method }
            }
            val (owner, method) = matches.firstOrNull()
                ?: unsupported(service, declaration, "Kotlin default call $name for ${declaration.method.desc} is missing or ambiguous")
            return SchedulerSites.Call(MethodRef(owner.name, name, method.desc), owner.isInterface(), true,
                owner.isPublic() && method.access and ACC_PUBLIC != 0 && declaration.owner.isPublic())
        }

        private fun accessible(type: String): Boolean {
            val element = if (type.startsWith("[")) {
                val component = Type.getType(type.replace('.', '/')).elementType
                if (component.sort != Type.OBJECT) return true
                component.className
            } else type
            return context.classNode(element)?.isPublic() != false
        }

        private fun unsupported(service: String, member: Member, reason: String): Nothing =
            error("Scheduler service $service, member ${member.owner.name.binaryName()}.${member.method.name}${member.method.desc}: $reason")
    }
}
