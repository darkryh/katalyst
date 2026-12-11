package io.github.darkryh.katalyst.gradle

import io.github.darkryh.katalyst.discovery.model.ArchiveSeal
import io.github.darkryh.katalyst.discovery.model.ResourceOverlay
import org.gradle.api.Action
import org.gradle.api.GradleException
import org.gradle.api.Task
import org.gradle.api.file.FileCollection
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.JavaExec
import org.gradle.api.tasks.bundling.AbstractArchiveTask
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Qualifies the application JAR of a thin layout (start scripts, `java -jar` with a `Class-Path` manifest) as the last
 * action of its archive task, so the recorded outputs, the build cache and every distribution that copies the file
 * include the qualification.
 *
 * The JAR's manifest names its dependencies relative to the JAR, so qualification runs on a staged copy of the launch
 * layout: the JAR next to hard links (copies across file systems) of every runtime file, under the same file names an
 * installed distribution has. The qualified JAR is copied back over the build output.
 */
internal class QualifyThinArchive(
    private val runtime: FileCollection,
    private val planDirectory: File,
    private val staging: File,
) : Action<Task> {
    override fun execute(task: Task) {
        val archive = (task as AbstractArchiveTask).archiveFile.get().asFile
        val started = System.nanoTime()
        staging.deleteRecursively()
        val lib = staging.resolve("lib").also(File::mkdirs)
        val names = hashSetOf(archive.name)
        val launch = runtime.files.map { entry ->
            if (!entry.isFile) return@map entry
            if (!names.add(entry.name)) {
                throw GradleException("Katalyst AOT: cannot qualify ${archive.name}: two launch classpath entries are named " +
                    "'${entry.name}', but an installed layout keeps every dependency in one directory by file name.")
            }
            lib.resolve(entry.name).also { link ->
                try {
                    Files.createLink(link.toPath(), entry.toPath())
                } catch (_: Exception) {
                    Files.copy(entry.toPath(), link.toPath())
                }
            }
        }
        val staged = lib.resolve(archive.name)
        Files.copy(archive.toPath(), staged.toPath(), StandardCopyOption.REPLACE_EXISTING)
        val result = ArchiveSeal.sealThin(staged, planDirectory, launch)
        if (result != "sealed") throw qualificationFailure(archive, result, "thin")
        Files.copy(staged.toPath(), archive.toPath(), StandardCopyOption.REPLACE_EXISTING)
        staging.deleteRecursively()
        task.logger.lifecycle("Katalyst AOT: {} qualified for the AOT boot path ({} ms)", archive.name,
            (System.nanoTime() - started) / 1_000_000)
    }
}

/**
 * Qualifies a single-archive (fat) package once it is final. Qualification fails the archive task when the archive's
 * classes are not exactly the linked classes, which is what relocation, minimization and any other class-changing
 * transform produce.
 */
internal class QualifyFatArchive(private val planDirectory: File) : Action<Task> {
    override fun execute(task: Task) {
        val archive = (task as AbstractArchiveTask).archiveFile.get().asFile
        val started = System.nanoTime()
        val result = ArchiveSeal.seal(archive, planDirectory)
        if (result != "sealed") throw qualificationFailure(archive, result, "fat")
        task.logger.lifecycle("Katalyst AOT: {} qualified for the AOT boot path ({} ms)", archive.name,
            (System.nanoTime() - started) / 1_000_000)
    }
}

private fun qualificationFailure(archive: File, result: String, kind: String): GradleException {
    val reason = result.removePrefix("not sealed: ")
    val remedy = if (kind == "fat") {
        "A Katalyst application is linked against its exact class bytes, so the archive must contain them unchanged: " +
            "remove relocate(...), minimize() and any other transform that rewrites or drops classes from this task, " +
            "and keep the manifest free of a Class-Path attribute."
    } else {
        "Qualify the archive against the dependencies of the runtime classpath: keep its manifest Class-Path in the " +
            "order of runtimeClasspath, and do not exclude or rewrite classes of the application."
    }
    return GradleException("Katalyst AOT: ${archive.name} cannot be qualified for the AOT boot path: $reason. $remedy")
}

/** Whether [task] comes from the Shadow plugin (either plugin id's `ShadowJar` task type, by type hierarchy). */
internal fun isShadowArchive(task: Task): Boolean =
    generateSequence<Class<*>>(task.javaClass) { it.superclass }.any { it.name.endsWith(".ShadowJar") }

/** Fails a launch whose classpath carries the plans of more than one launch: it would select one by lookup order. */
internal class RejectAmbiguousPlans(private val knownPlans: FileCollection, private val owner: String) : Action<Task> {
    override fun execute(task: Task) {
        val known = knownPlans.files
        val present = (task as JavaExec).classpath.files.filter { it in known }
        if (present.size > 1) {
            throw GradleException("Katalyst AOT: the classpath of $owner carries ${present.size} launch plans " +
                "(${present.joinToString { it.parentFile.name + "/" + it.name }}) and none is selected explicitly. " +
                "Give each launch its own classpath containing exactly one plan.")
        }
    }
}

/** Allows optional resource overlays while preserving every entry of the linked layout in order. */
internal class RequireLinkedLayout(private val linked: FileCollection, private val owner: String) : Action<Task> {
    override fun execute(task: Task) {
        val expected = linked.files
        val effective = (task as JavaExec).classpath.files.toList()
        val retained = effective.filter { it in expected }
        val missing = expected - retained.toSet()
        val violations = effective.filterNot { it in expected }.mapNotNull { extra ->
            if (!extra.exists()) {
                return@mapNotNull "$extra does not exist".takeIf { extra.name.endsWith(".jar", ignoreCase = true) }
            }
            val forbidden = ResourceOverlay.offendingPath(extra) ?: return@mapNotNull null
            if (forbidden == extra) "$extra is not a directory" else "$extra contains $forbidden"
        }
        val reordered = missing.isEmpty() && retained != expected.toList()
        if (missing.isEmpty() && !reordered && violations.isEmpty()) return
        throw GradleException("Katalyst AOT: the classpath of $owner differs from the layout the plan was linked against" +
            (if (violations.isEmpty()) "" else "; invalid extra entries: " + violations.joinToString()) +
            (if (missing.isEmpty()) "" else "; missing entries: " + missing.joinToString { it.path }) +
            (if (reordered) "; the entries are in a different order" else "") +
            ". Extra resource-only directories are allowed if they contain no class files or META-INF/katalyst metadata. " +
            "Use the filesystem configuration directory (katalyst.config.dir or KATALYST_CONFIG_DIR) for local secrets. " +
            "Contribute extra classes through the module's dependencies (runtimeClasspath) so they are part of the " +
            "linked layout, or run the application from its installed distribution.")
    }
}

/** Rejects changes to a test classpath after its plan was attached. */
internal class RequireClasspathPlanLayout(private val linked: FileCollection) : Action<Task> {
    override fun execute(task: Task) {
        val expected = linked.files.toList()
        val effective = task.linkableClasspath.files.toList()
        if (effective == expected) return
        val extra = effective.filter { it !in expected }
        throw GradleException("Katalyst AOT: the classpath of ${task.path} was changed after its plan was linked" +
            (if (extra.isEmpty()) "" else "; extra entries: " + extra.joinToString { it.path }) +
            ". Configure the task's classpath during build script evaluation so the plan is linked against it.")
    }
}

/** Fails `run` when it would launch on another JVM feature version than the one the plan was linked for. */
internal class RequireLinkedJvm(private val linked: Provider<Int>, private val owner: String) : Action<Task> {
    override fun execute(task: Task) {
        val actual = (task as JavaExec).javaLauncher.orNull?.metadata?.languageVersion?.asInt() ?: return
        val expected = linked.get()
        if (actual != expected) {
            throw GradleException("Katalyst AOT: $owner launches on Java $actual but the plan was linked for Java $expected. " +
                "Configure the same toolchain for the module and for $owner (java.toolchain), so one JVM is linked and launched.")
        }
    }
}
