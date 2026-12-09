package io.github.darkryh.katalyst.tui.ui

import io.github.darkryh.dispatch.navigation.NavKey
import io.github.darkryh.katalyst.telemetry.model.MigrationState
import io.github.darkryh.katalyst.telemetry.model.PhaseStatus
import io.github.darkryh.katalyst.telemetry.model.TelemetrySnapshot
import io.github.darkryh.katalyst.tui.navigation.BootRoute
import io.github.darkryh.katalyst.tui.navigation.ConfigRoute
import io.github.darkryh.katalyst.tui.navigation.EventsRoute
import io.github.darkryh.katalyst.tui.navigation.HttpRoute
import io.github.darkryh.katalyst.tui.navigation.MigrationsRoute
import io.github.darkryh.katalyst.tui.navigation.PersistenceRoute
import io.github.darkryh.katalyst.tui.navigation.SchedulerRoute
import io.github.darkryh.katalyst.tui.navigation.TransactionsRoute
import io.github.darkryh.katalyst.tui.navigation.WebSocketsRoute
import io.github.darkryh.katalyst.tui.navigation.WiringRoute

/**
 * The inspector's ten sections, in reading order. [key] is the digit that jumps straight to the
 * section from the dashboard; [icon] is one glyph: a single-width Unicode symbol with no emoji
 * presentation (East Asian width "narrow"), so it takes exactly one cell in every terminal, needs no
 * special font, and takes the theme's colour; [command] is its name in the `/` palette.
 */
enum class Section(
    val key: Char,
    val icon: String,
    val title: String,
    val command: String,
    val description: String,
    val route: NavKey,
) {
    BOOT('1', "⏻", "Boot", "boot", "Startup phases, timings and warnings", BootRoute),
    WIRING('2', "⧉", "Wiring", "wiring", "Components and their dependencies", WiringRoute),
    HTTP('3', "⇄", "HTTP", "http", "Routes, request rates and latency", HttpRoute),
    SCHEDULER('4', "◷", "Scheduler", "scheduler", "Jobs, their runs and next fire time", SchedulerRoute),
    PERSISTENCE('5', "≣", "Persistence", "persistence", "Connection pool and repository use", PersistenceRoute),
    TRANSACTIONS('6', "⟲", "Transactions", "transactions", "Commits, rollbacks and their latency", TransactionsRoute),
    MIGRATIONS('7', "⇪", "Migrations", "migrations", "Applied and pending schema migrations", MigrationsRoute),
    EVENTS('8', "✦", "Events", "events", "Events and the handlers they reach", EventsRoute),
    WEBSOCKETS('9', "⇌", "WebSockets", "websockets", "Open sessions and frame traffic", WebSocketsRoute),
    CONFIG('0', "⌥", "Config", "config", "Resolved keys and where they came from", ConfigRoute),
    ;

    /** `⇄ HTTP` — how the section is named in titles. */
    val heading: String get() = "$icon $title"

    companion object {
        fun forKey(key: Char): Section? = entries.firstOrNull { it.key == key }
        fun forCommand(command: String): Section? = entries.firstOrNull { it.command == command.lowercase() }
    }
}

/** One line of live status for a section's home tile. */
data class SectionSummary(val text: String, val tone: Tone)

private val NO_DATA = SectionSummary("Waiting for data…", Tone.NEUTRAL)

/**
 * What each home tile says about its section right now: the one number that matters and a tone
 * that turns amber or red the moment something needs a look. A section the backend does not
 * report reads as "Not reported", never as zeros.
 */
fun sectionSummary(section: Section, snapshot: TelemetrySnapshot?): SectionSummary {
    snapshot ?: return NO_DATA
    return when (section) {
        Section.BOOT -> snapshot.boot?.let { boot ->
            val failed = boot.phases.firstOrNull { it.status == PhaseStatus.FAILED }
            val done = boot.phases.count { it.status == PhaseStatus.COMPLETED || it.status == PhaseStatus.SKIPPED }
            val total = boot.totalBootstrapTimeMs?.let(::formatMs)
            when {
                failed != null -> SectionSummary("Failed at ${failed.name}", Tone.BAD)
                done < boot.phases.size -> SectionSummary("Booting · $done of ${boot.phases.size} phases", Tone.INFO)
                boot.criticalCount > 0 -> SectionSummary("Booted with ${plural(boot.criticalCount, "critical warning")}", Tone.BAD)
                boot.warningCount > 0 -> SectionSummary("Booted in ${total ?: "—"} · ${plural(boot.warningCount, "warning")}", Tone.WARN)
                else -> SectionSummary("Booted in ${total ?: "—"} · clean", Tone.OK)
            }
        }
        Section.WIRING -> snapshot.wiring?.let { wiring ->
            when {
                !wiring.isValid -> SectionSummary(plural(wiring.totalErrors, "wiring error"), Tone.BAD)
                wiring.nodeCount > 0 ->
                    SectionSummary("${plural(wiring.nodeCount, "component")} · ${plural(wiring.edgeCount, "dependency", "dependencies")}", Tone.OK)
                else -> SectionSummary("Valid · no graph reported", Tone.NEUTRAL)
            }
        }
        Section.HTTP -> snapshot.http?.let { http ->
            val errors5 = http.statusClassCounts["5xx"] ?: 0
            val errors4 = http.statusClassCounts["4xx"] ?: 0
            val p95 = http.perRoute.maxOfOrNull { it.p95Ms }
            val parts = buildList {
                add(plural(http.totalRequests, "request"))
                if (errors4 > 0) add("4xx $errors4")
                if (errors5 > 0) add("5xx $errors5")
                if (p95 != null && http.totalRequests > 0) add("p95 ${formatMs(p95.toLong())}")
            }
            when {
                http.totalRequests == 0L -> SectionSummary("${plural(http.routes.size, "route")} · no requests yet", Tone.NEUTRAL)
                errors5 > 0 -> SectionSummary(parts.joinToString(" · "), Tone.BAD)
                else -> SectionSummary(parts.joinToString(" · "), Tone.OK)
            }
        }
        Section.SCHEDULER -> snapshot.scheduler?.let { scheduler ->
            val failing = scheduler.jobs.count { it.consecutiveFailures > 0 }
            val next = scheduler.jobs.mapNotNull { it.nextFireEpochMs }.minOrNull()
            when {
                scheduler.jobs.isEmpty() -> SectionSummary("No scheduled jobs", Tone.NEUTRAL)
                failing > 0 -> SectionSummary("${plural(failing, "job")} failing", Tone.BAD)
                else -> SectionSummary(
                    plural(scheduler.jobs.size, "job") + (next?.let { " · next in ${formatCountdown(snapshot.capturedAtEpochMs, it)}" } ?: ""),
                    Tone.OK,
                )
            }
        }
        Section.PERSISTENCE -> snapshot.persistence?.let { persistence ->
            val pool = persistence.pool
            when {
                !persistence.databaseConfigured -> SectionSummary("No database configured", Tone.NEUTRAL)
                pool == null -> SectionSummary("Pool not reported", Tone.NEUTRAL)
                pool.leakAlarms > 0 -> SectionSummary(plural(pool.leakAlarms, "connection leak"), Tone.BAD)
                pool.connectionTimeouts > 0 || pool.pending > 0 ->
                    SectionSummary("${pool.pending} waiting · ${plural(pool.connectionTimeouts, "timeout")}", Tone.WARN)
                else -> SectionSummary("Pool ${pool.active} busy of ${pool.total} (max ${pool.maxPoolSize})", Tone.OK)
            }
        }
        Section.TRANSACTIONS -> snapshot.transactions?.let { tx ->
            val text = "${tx.committed} committed · ${tx.rolledBack} rolled back"
            when {
                tx.timedOut > 0 -> SectionSummary("$text · ${tx.timedOut} timed out", Tone.BAD)
                tx.failed > 0 || tx.rolledBack > 0 -> SectionSummary(text, Tone.WARN)
                tx.committed == 0L -> SectionSummary("No transactions yet", Tone.NEUTRAL)
                else -> SectionSummary(text, Tone.OK)
            }
        }
        Section.MIGRATIONS -> snapshot.migrations?.let { migrations ->
            val applied = migrations.entries.count { it.state == MigrationState.APPLIED || it.state == MigrationState.BASELINED }
            val pending = migrations.entries.count { it.state == MigrationState.PENDING }
            when {
                migrations.recentFailures.isNotEmpty() -> SectionSummary("Failed: ${migrations.recentFailures.last().id}", Tone.BAD)
                migrations.entries.any { it.checksumDrift } -> SectionSummary("Checksum drift detected", Tone.BAD)
                pending > 0 -> SectionSummary("$applied applied · $pending pending", Tone.WARN)
                migrations.entries.isEmpty() -> SectionSummary("No migrations", Tone.NEUTRAL)
                else -> SectionSummary("$applied applied · up to date", Tone.OK)
            }
        }
        Section.EVENTS -> snapshot.events?.let { events ->
            when {
                events.handlersFailed > 0 -> SectionSummary(plural(events.handlersFailed, "handler failure"), Tone.BAD)
                events.deadEvents > 0 -> SectionSummary("${plural(events.deadEvents, "event")} with no handler", Tone.WARN)
                events.totalPublished == 0L -> SectionSummary("${plural(events.subscriptions.size, "event type")} · none published", Tone.NEUTRAL)
                else -> SectionSummary("${events.totalPublished} published · ${events.handlersSucceeded} handled", Tone.OK)
            }
        }
        Section.WEBSOCKETS -> snapshot.webSockets?.let { ws ->
            val text = "${ws.activeSessions} open · ${ws.opened} since start"
            when {
                !ws.pluginInstalled -> SectionSummary("Not installed", Tone.NEUTRAL)
                ws.handlerErrors > 0 -> SectionSummary("$text · ${plural(ws.handlerErrors, "error")}", Tone.BAD)
                ws.keepaliveDisabled || ws.frameSizeUnbounded -> SectionSummary("$text · check limits", Tone.WARN)
                else -> SectionSummary(text, Tone.OK)
            }
        }
        Section.CONFIG -> snapshot.config?.let { config ->
            SectionSummary("${plural(config.totalKeys, "key")} · profile ${config.activeProfile ?: "default"}", Tone.NEUTRAL)
        }
    } ?: SectionSummary("Not reported", Tone.NEUTRAL)
}

/** `1 request`, `3 requests`; irregular plurals via [many]. */
internal fun plural(count: Number, one: String, many: String = one + "s"): String =
    "$count ${if (count.toLong() == 1L) one else many}"
