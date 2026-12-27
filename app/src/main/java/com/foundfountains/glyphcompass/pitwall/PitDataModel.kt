package com.foundfountains.glyphcompass.pitwall

import java.time.Instant
import kotlinx.serialization.Serializable

@Serializable
internal enum class RaceKind(val glyph: String, val hours: Long, val resultsPath: String?) {
    FP1("FP1", 2, null), FP2("FP2", 2, null), FP3("FP3", 2, null),
    SPRINT_QUALIFYING("SQ", 2, null), QUALIFYING("QUAL", 3, "qualifying"),
    SPRINT("SPR", 3, "sprint"), RACE("RACE", 5, "results")
}

@Serializable
internal data class Window(val season: Int, val round: Int, val kind: RaceKind, val start: Long) {
    val id get() = "$season/$round/${kind.name}"
    // Provider-published start with a conservative cap for delays and red flags, not a predicted finish.
    val end get() = start + kind.hours * 3_600_000
    fun contains(now: Long) = now in start until end
}

internal fun canResumeCachedQualifying(incoming: Window, completed: Window, fresh: Boolean): Boolean =
    fresh && incoming.id == completed.id && incoming.start == completed.start &&
        (incoming.kind == RaceKind.QUALIFYING || incoming.kind == RaceKind.SPRINT_QUALIFYING)

@Serializable
internal data class Classification(val windowId: String, val drivers: List<Driver>)

@Serializable
internal data class SessionResult(val window: Window, val drivers: List<Driver>)

internal fun newerSessionResult(current: SessionResult?, incoming: SessionResult?): SessionResult? = when {
    incoming == null || incoming.drivers.none { it.position != null } -> current
    current == null || incoming.window.start > current.window.start -> incoming
    incoming.window.start == current.window.start && incoming.window.kind == current.window.kind &&
        incoming.drivers.count { it.position != null } >= current.drivers.count { it.position != null } -> incoming
    else -> current
}

@Serializable
internal data class PitCache(
    val windows: List<Window> = emptyList(),
    val updated: Long = 0,
    val roster: List<Driver> = emptyList(),
    val classifications: List<Classification> = emptyList(),
    val completedIds: List<String> = emptyList(),
    val latestGrandPrix: Classification? = null,
    val grandPrixUpdated: Long? = null,
    val lastSession: SessionResult? = null
) {
    fun candidate(now: Long) = windows.filter { it.contains(now) }.maxByOrNull { it.start }

    /** An observed finish supersedes the last published result while classification is pending. */
    fun currentGrandPrix(): Classification? {
        val result = latestGrandPrix ?: return null
        val race = raceOrder(result.windowId) ?: return null
        return result.takeUnless { completedIds.any { id -> raceOrder(id)?.let { it > race } == true } }
    }

    private fun raceOrder(id: String): Long? {
        val (year, round, kind) = id.split('/').takeIf { it.size == 3 } ?: return null
        if (kind != RaceKind.RACE.name) return null
        return (year.toLongOrNull() ?: return null) * 1000 + (round.toIntOrNull()?.takeIf { it in 1..999 } ?: return null)
    }
    fun offTrack(now: Long): Session.OffTrack {
        val last = windows.filter { it.start <= now }.maxByOrNull { it.start }
        val next = windows.filter { it.start > now }.minByOrNull { it.start }
        return Session.OffTrack(classifications.firstOrNull { it.windowId == last?.id }?.drivers.orEmpty(),
            next?.let { NextSession(it.kind.glyph, Instant.ofEpochMilli(it.start)) })
    }
}

internal enum class FeedStatus { IDLE, WAITING, LIVE, STALE, UNAUTHENTICATED, UNAVAILABLE, RATE_LIMITED, FINISHED }
internal const val FRESH_MS = 60_000L
internal const val POLL_MS = 20_000L

internal data class Feed(
    val window: Window? = null,
    val session: Session.Live? = null,
    val receivedElapsed: Long? = null,
    val status: FeedStatus = FeedStatus.IDLE,
    val started: Boolean = false
) {
    fun isFresh(elapsed: Long) = status == FeedStatus.LIVE && receivedElapsed?.let { elapsed - it in 0 until FRESH_MS } == true
}

internal data class Control(val at: Instant, val category: String, val flag: String, val scope: String,
    val message: String, val lap: Int?, val sector: Int? = null)
internal data class RaceState(val started: Boolean, val finished: Boolean, val alerts: List<Alert>, val lap: Int?)

/** Process the session's deduplicated race-control history in timestamp order. */
internal fun interpretControl(rows: Collection<Control>, kind: RaceKind? = null): RaceState =
    ControlHistory(kind).apply { rows.sortedBy { it.at }.forEach(::accept) }.snapshot()

internal class ControlHistory(private val kind: RaceKind?, private val historical: Boolean = false) {
    private var started = false
    private var finished = false
    private var lap: Int? = null
    private val active = mutableMapOf<Critical, Alert>()
    private var trackYellow = false
    private val yellowSectors = mutableSetOf<Int>()

    fun accept(row: Control) {
        if (finished) return
        val (at, category, flag, scope, msg, lapNo, sector) = row
        val global = scope == "TRACK" || scope.isBlank()
        fun show(kind: Critical) { active.putIfAbsent(kind, Alert("$at:$kind", kind)) }
        val pitExitOpen = global && msg == "GREEN LIGHT - PIT EXIT OPEN"
        // The pit exit opens before the formation lap; that alone does not start a race or sprint.
        val canStartAtPitExit = kind != RaceKind.RACE && kind != RaceKind.SPRINT
        if (msg in setOf("SESSION STARTED", "SESSION RESUMED", "SESSION RESTARTED") ||
            (pitExitOpen && (started || canStartAtPitExit)) ||
            (global && flag in setOf("GREEN", "CLEAR") && (active.isNotEmpty() || trackYellow || yellowSectors.isNotEmpty()))) {
            started = true
            active.clear()
            trackYellow = false
            yellowSectors.clear()
        }
        if (msg in setOf("SESSION FINISHED", "SESSION ENDED", "SESSION ABORTED") ||
            (global && flag in setOf("CHEQUERED", "CHEQUERED FLAG") &&
                kind !in setOf(RaceKind.QUALIFYING, RaceKind.SPRINT_QUALIFYING))) {
            started = true
            finished = true
            active.clear()
            trackYellow = false
            yellowSectors.clear()
            if (lapNo != null && lapNo > 0) lap = maxOf(lap ?: 0, lapNo)
            return
        }
        if (global && flag == "RED" || msg == "SESSION SUSPENDED") {
            started = true
            active.keys.removeAll { it != Critical.RED }
            trackYellow = false
            yellowSectors.clear()
            show(Critical.RED)
        }
        if (flag in setOf("YELLOW", "DOUBLE YELLOW")) {
            started = true
            if (global) trackYellow = true else if (sector != null) yellowSectors.add(sector)
            if (Critical.RED !in active && Critical.SC !in active && Critical.VSC !in active) {
                show(Critical.YELLOW)
            }
        }
        if (flag == "CLEAR" && !global && sector != null) {
            yellowSectors.remove(sector)
            if (!trackYellow && yellowSectors.isEmpty()) active.remove(Critical.YELLOW)
        }
        if (category == "SAFETYCAR" || category == "SAFETY CAR") {
            val kind = if (msg.startsWith("VIRTUAL SAFETY CAR")) Critical.VSC else Critical.SC
            if (msg.endsWith("DEPLOYED") && Critical.RED !in active) {
                started = true
                active.keys.removeAll { it != kind }
                show(kind)
            }
            if (msg.endsWith("ENDED") || msg.endsWith("WITHDRAWN")) active.remove(kind)
            // "IN THIS LAP" and "ENDING" do not end a neutralization.
        }
        if ((started || historical) && lapNo != null && lapNo > 0) lap = maxOf(lap ?: 0, lapNo)
    }
    fun snapshot(): RaceState {
        val alerts = active.values.toMutableList()
        if (alerts.none { it.kind != Critical.YELLOW } && (trackYellow || yellowSectors.isNotEmpty()) &&
            alerts.none { it.kind == Critical.YELLOW }) {
            alerts.add(Alert("yellow", Critical.YELLOW))
        }
        return RaceState(started, finished, alerts, lap)
    }
}

internal fun retryDelayMillis(header: String?, attempt: Int, wall: Long): Long {
    val retry = header?.toLongOrNull()?.coerceIn(0, 86_400)?.times(1000) ?: runCatching {
        java.time.ZonedDateTime.parse(header.orEmpty(), java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
            .toInstant().toEpochMilli() - wall
    }.getOrDefault(0)
    return maxOf(retry, (POLL_MS shl attempt.coerceIn(0, 4)).coerceAtMost(300_000))
}
