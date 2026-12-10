package io.github.darkryh.katalyst.gradle

import org.gradle.api.Project
import org.gradle.api.attributes.Attribute
import org.gradle.api.attributes.AttributeCompatibilityRule
import org.gradle.api.attributes.AttributeContainer
import org.gradle.api.attributes.AttributeDisambiguationRule
import org.gradle.api.attributes.CompatibilityCheckDetails
import org.gradle.api.attributes.MultipleCandidatesDetails
import org.gradle.api.attributes.java.TargetJvmVersion
import org.gradle.api.plugins.JavaPlugin
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.tasks.SourceSet
import org.gradle.jvm.tasks.Jar
import java.util.concurrent.Callable

internal val LINKAGE: Attribute<String> = Attribute.of("io.github.darkryh.katalyst.linkage", String::class.java)
internal const val UNLINKED = "unlinked"
private const val LINKED = "linked"

internal fun registerLinkageAttribute(target: Project) {
    target.dependencies.attributesSchema.attribute(LINKAGE) {
        it.compatibilityRules.add(LinkageCompatibility::class.java)
        it.disambiguationRules.add(LinkageDisambiguation::class.java)
    }
}

internal abstract class LinkageCompatibility : AttributeCompatibilityRule<String> {
    override fun execute(details: CompatibilityCheckDetails<String>) {
        if (details.consumerValue == UNLINKED && details.producerValue == LINKED) details.compatible()
    }
}

internal abstract class LinkageDisambiguation : AttributeDisambiguationRule<String> {
    override fun execute(details: MultipleCandidatesDetails<String>) {
        val preferred = details.consumerValue ?: LINKED
        if (preferred in details.candidateValues) details.closestMatch(preferred)
    }
}

internal fun exposeUnlinkedRuntime(target: Project, main: SourceSet) {
    val runtime = target.configurations.getByName(JavaPlugin.RUNTIME_ELEMENTS_CONFIGURATION_NAME)
    runtime.attributes.attribute(LINKAGE, LINKED)

    val resources = target.files(Callable { main.output.resourcesDir }).builtBy(main.processResourcesTaskName)
    val jar = target.tasks.register("katalystUnlinkedJar", Jar::class.java) {
        it.group = "build"
        it.description = "Assembles the application classes and resources for dependent test suites."
        it.archiveClassifier.set(UNLINKED)
        it.from(main.output.classesDirs, resources)
    }
    val unlinked = target.configurations.consumable("katalystUnlinkedRuntimeElements") {
        it.description = "Application runtime without a production boot plan."
        it.attributes.attribute(LINKAGE, UNLINKED)
        it.outgoing.artifact(jar)
    }
    // Mirror the Java runtime variant after other plugins have contributed attributes and capabilities.
    val java = target.extensions.getByType(JavaPluginExtension::class.java)
    val targetJvm = target.provider { java.targetCompatibility.majorVersion.toInt() }
    target.afterEvaluate {
        unlinked.configure { variant ->
            variant.extendsFrom(*runtime.extendsFrom.toTypedArray())
            runtime.outgoing.capabilities.forEach { variant.outgoing.capability(it) }
            runtime.attributes.keySet().filter { it != LINKAGE }.forEach { attribute ->
                variant.attributes.copyFrom(target, runtime.attributes, attribute)
            }
            if (!variant.attributes.contains(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE)) {
                variant.attributes.attributeProvider(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, targetJvm)
            }
        }
    }
}

private fun <T : Any> AttributeContainer.copyFrom(target: Project, source: AttributeContainer, attribute: Attribute<T>) {
    attributeProvider(attribute, target.provider { source.getAttribute(attribute) })
}
