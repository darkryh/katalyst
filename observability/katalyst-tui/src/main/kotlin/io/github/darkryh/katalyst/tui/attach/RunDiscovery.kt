package io.github.darkryh.katalyst.tui.attach

import io.github.darkryh.katalyst.telemetry.model.RunDescriptor
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Read-only enumeration of the per-run discovery descriptors a Katalyst backend writes to
 * `${XDG_STATE_HOME:-~/.katalyst}/run/<pid>.json`. Everything here is fully guarded: a missing
 * directory, an unreadable file, or a malformed / stale descriptor is silently skipped so the TUI
 * never crashes on a dead or half-written backend.
 */
object RunDiscovery {

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    /** The directory backends drop their `<pid>.json` descriptors into. Never touches the filesystem. */
    fun runDirectory(): File {
        val xdg = System.getenv("XDG_STATE_HOME")?.takeIf { it.isNotBlank() }
        val base = if (xdg != null) File(File(xdg), "katalyst") else File(System.getProperty("user.home"), ".katalyst")
        return File(base, "run")
    }

    /**
     * Parse the descriptors worth looking at. Returns an empty list on any I/O failure.
     *
     * A descriptor is named after its process (`<pid>.json`), so a file whose process is gone is
     * skipped without being read: killed backends leave their files behind, and the inspector polls
     * every second or so — reading hundreds of dead descriptors each time was most of its garbage.
     *
     * @param onlyPid read just this process's descriptor (the embedded inspector watches its host only).
     * @param includeDead also read descriptors of processes that no longer exist (diagnostics).
     */
    fun discover(
        onlyPid: Long? = null,
        includeDead: Boolean = false,
        dir: File = runDirectory(),
        isAlive: (Long) -> Boolean = ::isAlive,
    ): List<RunDescriptor> {
        if (onlyPid != null) return listOfNotNull(File(dir, "$onlyPid.json").takeIf { it.isFile }?.let(::parse))
        val files = runCatching {
            dir.listFiles { file -> file.isFile && file.name.endsWith(".json") }
        }.getOrNull() ?: return emptyList()
        return files
            .filter { file -> includeDead || file.name.removeSuffix(".json").toLongOrNull()?.let(isAlive) ?: true }
            .sortedBy { it.name }
            .mapNotNull { parse(it) }
    }

    /**
     * Whether the process behind a descriptor still exists. A backend killed outright (SIGKILL, a crash,
     * power loss) never gets to mark its descriptor STOPPED, so its file keeps claiming RUNNING forever.
     * Unknown (the platform cannot tell) counts as alive, so nothing is hidden on a guess.
     */
    fun isAlive(pid: Long): Boolean =
        runCatching { ProcessHandle.of(pid).map { it.isAlive }.orElse(false) }.getOrDefault(true)

    private fun parse(file: File): RunDescriptor? = runCatching {
        json.decodeFromString(RunDescriptor.serializer(), file.readText())
    }.getOrNull()
}
