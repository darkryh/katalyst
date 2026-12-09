package io.github.darkryh.katalyst.tui.viewmodel

import io.github.darkryh.dispatch.viewmodel.StateViewModel
import io.github.darkryh.katalyst.telemetry.model.DescriptorStatus
import io.github.darkryh.katalyst.telemetry.model.RunDescriptor
import io.github.darkryh.katalyst.telemetry.model.TelemetrySnapshot
import io.github.darkryh.katalyst.tui.attach.RunDiscovery
import io.github.darkryh.katalyst.tui.ui.SessionLedger
import io.github.darkryh.katalyst.tui.attach.ShutdownCoordinator
import io.github.darkryh.katalyst.tui.attach.TelemetryClient
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.milliseconds

/** Attach lifecycle for the currently selected backend. */
sealed interface AttachStatus {
    /** Enumerating run descriptors; nothing selected yet. */
    data object Discovering : AttachStatus

    /** A live snapshot was just fetched from [descriptor]. */
    data class Attached(val descriptor: RunDescriptor) : AttachStatus

    /** No backend selectable, or the selected one stopped responding. */
    data object Detached : AttachStatus
}

/**
 * Immutable UI state observed by every screen through the top-level snapshot seam. Screens never see
 * this type directly — they receive [snapshot] (or one of its sections). The chrome reads the whole
 * thing.
 */
data class InspectorUiState(
    val attach: AttachStatus = AttachStatus.Discovering,
    val snapshot: TelemetrySnapshot? = null,
    val backends: List<RunDescriptor> = emptyList(),
    val selected: RunDescriptor? = null,
    val lastError: String? = null,
)

/**
 * Drives discovery + polling in its own [viewModelScope] and exposes an immutable [state] StateFlow.
 * Never throws on backend errors: discovery failures yield an empty backend list, and a dead backend
 * flips [AttachStatus.Detached] while retaining the last good snapshot for continuity.
 *
 * Held at app scope (obtained via `viewModel { InspectorViewModel() }` above `NavDisplay`), so it
 * survives navigation between tiles. The [TelemetryClient] is registered as a closeable and shut
 * down when the view model clears.
 */
class InspectorViewModel(
    /** Pin discovery to this backend pid (embedded mode passes its host process); null = free. */
    private val preferredPid: Long? = null,
) : StateViewModel<InspectorUiState>(InspectorUiState()) {

    private val client = TelemetryClient()

    /**
     * Stops the attached backend on request, over the same client that polls it.
     *
     * Deliberately not built where it is used: the footer composes and recomposes, and a coordinator
     * created there would either leak an HTTP client per composition or need a lifecycle the footer
     * has no way to own. Here it inherits the one the view model already closes.
     */
    val shutdownCoordinator: ShutdownCoordinator = ShutdownCoordinator(client)

    init {
        addCloseable(client)
        launch { runLoop() }
    }

    /** Manually pin a backend (e.g. from a future picker); the loop keeps it selected while alive. */
    fun select(descriptor: RunDescriptor) {
        updateState { it.copy(selected = descriptor) }
    }

    /**
     * While true the loop slows to one poll every [IDLE_POLL_MS] — the UI sets this when Dispatch
     * hibernates. An unwatched inspector stays cheap, but a monitor left open still updates (a cron
     * run, a new request): it used to freeze completely. Volatile: written by the UI, read by the
     * poll coroutine.
     */
    @Volatile
    var idle: Boolean = false

    private suspend fun runLoop() {
        while (true) {
            val found = liveDescriptors(runCatching { RunDiscovery.discover(onlyPid = preferredPid) }.getOrDefault(emptyList()))
            val ordered = attachCandidates(found, preferredPid, currentState.selected?.pid)

            when (val live = attachToFirstLive(ordered)) {
                null -> updateState {
                    it.copy(
                        backends = found,
                        selected = ordered.firstOrNull(),
                        snapshot = it.snapshot, // retain last-good for continuity while detached
                        attach = AttachStatus.Detached,
                        lastError = ordered.firstOrNull()
                            ?.let { d -> "No response from ${d.appName} (pid ${d.pid})" },
                    )
                }

                else -> updateState {
                    SessionLedger.observe(live.second)
                    it.copy(
                        backends = found,
                        selected = live.first,
                        snapshot = live.second,
                        attach = AttachStatus.Attached(live.first),
                        lastError = null,
                    )
                }
            }
            // Poll hot until an attached backend finishes booting — the embedded inspector starts
            // BEFORE the telemetry transport, so discovery itself must also be fast or the early
            // boot phases scroll past unseen. Settle to the dashboard cadence once boot completes.
            val settled = currentState.attach is AttachStatus.Attached &&
                currentState.snapshot?.health?.bootComplete == true
            delay(
                when {
                    !settled -> 250
                    idle -> IDLE_POLL_MS
                    else -> 1_500
                }.milliseconds,
            )
        }
    }

    /** Probe candidates in order and attach to the first that returns a snapshot; null if none do. */
    private suspend fun attachToFirstLive(
        candidates: List<RunDescriptor>,
    ): Pair<RunDescriptor, TelemetrySnapshot>? {
        for (descriptor in candidates) {
            val snapshot = runCatching { client.fetchSnapshot(descriptor) }.getOrNull()
            if (snapshot != null) return descriptor to snapshot
        }
        return null
    }
}

/**
 * Descriptors worth probing: not marked STOPPED/STOPPING by their backend, and whose process still
 * exists — a leftover file from a killed backend would otherwise show as "No response" forever.
 */
internal fun liveDescriptors(
    found: List<RunDescriptor>,
    isAlive: (Long) -> Boolean = RunDiscovery::isAlive,
): List<RunDescriptor> = found.filter {
    it.status != DescriptorStatus.STOPPED && it.status != DescriptorStatus.STOPPING && isAlive(it.pid)
}

/**
 * The order in which to try backends. Embedded ([preferredPid] set): only the host process — even
 * before its descriptor appears, the inspector waits for it instead of showing some other backend
 * on the machine. Standalone: the previous selection first, then every other live backend, so a
 * backend that stops answering never traps the inspector.
 */
internal fun attachCandidates(
    found: List<RunDescriptor>,
    preferredPid: Long?,
    previousPid: Long?,
): List<RunDescriptor> {
    if (preferredPid != null) return found.filter { it.pid == preferredPid }
    return buildList {
        previousPid?.let { pid -> found.firstOrNull { it.pid == pid }?.let(::add) }
        addAll(found.filter { it.pid != previousPid })
    }
}

/** Poll interval while the inspector is idle (hibernated): slow, but never frozen. */
internal const val IDLE_POLL_MS: Long = 5_000
