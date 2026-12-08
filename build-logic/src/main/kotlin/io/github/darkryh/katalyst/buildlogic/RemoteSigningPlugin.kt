package io.github.darkryh.katalyst.buildlogic

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.provider.Property
import org.gradle.api.publish.maven.tasks.PublishToMavenRepository
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.TaskAction
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.register
import org.gradle.kotlin.dsl.withType
import org.gradle.plugins.signing.SigningExtension
import org.gradle.work.DisableCachingByDefault

/** Allows unsigned local publications and requires a signatory for remote publishing. */
class RemoteSigningPlugin : Plugin<Project> {
    override fun apply(project: Project) = with(project) {
        pluginManager.withPlugin("signing") {
            val signing = extensions.getByType<SigningExtension>()
            // Keep signature artifacts wired for every publication. Only remote publish tasks
            // need to fail when no signatory is configured.
            signing.isRequired = false
            val verify = tasks.register<VerifyRemoteSigning>("verifyRemoteSigning") {
                hasSignatory.set(signing.signatory != null)
            }
            tasks.withType<PublishToMavenRepository>().configureEach {
                dependsOn(verify)
            }
        }
    }
}

/** Checks for a configured signatory before a repository publication can run. */
@DisableCachingByDefault(because = "Validates the configured signatory")
abstract class VerifyRemoteSigning : DefaultTask() {
    @get:Input
    abstract val hasSignatory: Property<Boolean>

    @TaskAction
    fun verify() {
        if (!hasSignatory.get()) {
            throw GradleException("Remote Maven publication requires a signing key.")
        }
    }
}
