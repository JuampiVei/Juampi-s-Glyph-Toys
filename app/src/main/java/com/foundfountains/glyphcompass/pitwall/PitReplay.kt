package com.foundfountains.glyphcompass.pitwall

import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

internal data class HistoricalSession(
    val key: Int,
    val name: String,
    val place: String,
    val start: Instant,
    val end: Instant,
) {
    val label get() = "${start.atOffset(ZoneOffset.UTC).toLocalDate()} UTC · $place · $name"
    val kind get() = when (name) {
        "Race" -> RaceKind.RACE
        "Sprint" -> RaceKind.SPRINT
        "Qualifying" -> RaceKind.QUALIFYING
        "Sprint Qualifying", "Sprint Shootout" -> RaceKind.SPRINT_QUALIFYING
        else -> RaceKind.FP1
    }

    // Leave a full day for delays, publication and the historical access boundary.
    fun eligible(now: Instant) = key > 0 && Duration.between(start, end) in
        Duration.ofSeconds(1)..Duration.ofHours(8) && end.isBefore(historyCutoff(now))
}

internal fun historyCutoff(now: Instant): Instant = now.minus(Duration.ofDays(1))

internal enum class ReplaySpeed(val multiplier: Int) { X10(10), X30(30), X60(60) }
internal enum class ReplayPhase { IDLE, DOWNLOADING, READY, PLAYING, ENDED }
internal data class ReplayUi(
    val sessions: List<HistoricalSession> = emptyList(),
    val selected: HistoricalSession? = null,
    val phase: ReplayPhase = ReplayPhase.IDLE,
    val loadingSessions: Boolean = false,
    val message: String? = null,
    val retryAt: Long = 0,
    val speed: ReplaySpeed = ReplaySpeed.X30,
)

internal class ReplayTimeline private constructor(
    private val session: HistoricalSession,
    val roster: List<Driver>,
    private val order: Map<Int, List<PositionSample>>,
    private val controls: List<Pair<Instant, RaceState>>,
    private val start: Instant,
    private val end: Instant,
) {
    val durationMs = Duration.between(start, end).toMillis()

    fun timeAt(startedAt: Long, elapsed: Long, speed: ReplaySpeed): Long =
        ((elapsed - startedAt).coerceIn(0, durationMs) * speed.multiplier).coerceAtMost(durationMs)

    fun frame(offsetMs: Long): Session.Replay {
        val at = start.plusMillis(offsetMs.coerceIn(0, durationMs))
        val control = controls.asOf(at) { it.first }?.second
        return Session.Replay(Session.Live("replay:${session.key}", true,
            roster.map { driver -> driver.copy(position = order[driver.number]?.asOf(at) { it.at }?.rank) },
            control?.lap?.takeIf { session.kind in setOf(RaceKind.RACE, RaceKind.SPRINT) }?.let { Progress.Laps(it, null) },
            control?.alerts.orEmpty()))
    }

    companion object {
        fun build(session: HistoricalSession, roster: List<Driver>, positions: List<PositionSample>,
                  control: List<Control>): ReplayTimeline? {
            val numbers = roster.mapNotNull { it.number }.toSet()
            val samples = positions.filter { it.at in session.start..session.end && it.number in numbers && it.rank > 0 }
                .sortedBy { it.at }
            if (samples.isEmpty()) return null
            val reducer = ControlHistory(session.kind, historical = true)
            val states = control.filter { it.at in session.start..session.end }.distinct().sortedBy { it.at }
                .map { reducer.accept(it); it.at to reducer.snapshot() }
            // Keep the recorded running order through the last recorded position, even after the winner's flag.
            val end = maxOf(samples.last().at, states.lastOrNull()?.first ?: samples.last().at)
            val start = minOf(samples.first().at, states.firstOrNull()?.first ?: samples.first().at)
            return ReplayTimeline(session, roster, samples.groupBy { it.number }, states, start,
                maxOf(end, start.plusSeconds(1)))
        }
    }
}

private inline fun <T> List<T>.asOf(at: Instant, time: (T) -> Instant): T? {
    var low = 0
    var high = size
    while (low < high) {
        val middle = (low + high) ushr 1
        if (time(this[middle]) <= at) low = middle + 1 else high = middle
    }
    return getOrNull(low - 1)
}
