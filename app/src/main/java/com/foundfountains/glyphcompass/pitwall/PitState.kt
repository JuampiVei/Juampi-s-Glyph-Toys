package com.foundfountains.glyphcompass.pitwall

import java.time.Instant
import kotlinx.serialization.Serializable

@Serializable enum class Density { MINIMAL, FULL }
@Serializable enum class IdFormat { ACRONYM, NUMBER }
enum class Critical { RED, SC, VSC, YELLOW }

@Serializable data class UserPreferences(
    val favoriteIds: List<String> = emptyList(),
    val includeTop3: Boolean = true,
    val density: Density = Density.MINIMAL,
    val idFormat: IdFormat = IdFormat.ACRONYM,
    val showSc: Boolean = true,
    val showVsc: Boolean = true,
    val showRed: Boolean = true,
    val showYellow: Boolean = true,
    val returnSeconds: Int = 15,
    val selectedFavoriteId: String? = null,
) {
    fun shows(kind: Critical) = when (kind) {
        Critical.RED -> showRed
        Critical.SC -> showSc
        Critical.VSC -> showVsc
        Critical.YELLOW -> showYellow
    }
}

@Serializable data class Driver(val id: String, val code: String?, val number: Int?, val position: Int?)
sealed interface Progress {
    data class Laps(val current: Int?, val total: Int?) : Progress
    data class SessionClock(val remainingSeconds: Long?) : Progress
}
data class Alert(val episodeId: String, val kind: Critical)
data class NextSession(val label: String, val startsAt: Instant)

sealed interface Session {
    data object Waiting : Session  // ventana abierta, sin confirmaciÃ³n de inicio
    data class Live(
        val key: String,
        val fresh: Boolean,
        val drivers: List<Driver>,
        val progress: Progress?,
        val alerts: List<Alert>,       // incidente global vigente, no el Ãºltimo mensaje recibido
    ) : Session
    data class Replay(val recorded: Live) : Session
    data class OffTrack(val podium: List<Driver>, val next: NextSession?) : Session
}

enum class OffPage { PODIUM, COUNTDOWN }
data class ToyState(
    val sessionKey: String? = null,
    val selectedId: String? = null,
    val lastPressAt: Long? = null,
    val revealUntil: Long = 0,
    val offPage: OffPage = OffPage.PODIUM,
    val alertId: String? = null,
    val blinkUntil: Long = 0,
)

sealed interface View {
    data object Waiting : View
    data object Stale : View
    data object NoDriver : View
    data class Position(val position: Int?) : View
    data class Identifier(val label: String) : View
    data class Full(val position: Int?, val label: String, val progress: Progress?) : View
    data class Warning(val kind: Critical, val blink: Boolean) : View
    data class Podium(val labels: List<String>) : View
    data class Countdown(val next: NextSession?) : View
    data class Replay(val frame: View) : View
}

// El runtime invoca step en cambios de snapshot, preferencias, pulsaciÃ³n o vencimiento.
// now es elapsedRealtime en ms; solo LongPress pasa longPress=true.
fun step(old: ToyState, session: Session, p: UserPreferences, now: Long,
         longPress: Boolean = false): Pair<ToyState, View> {
    when (session) {
        is Session.Replay -> {
            val (next, view) = step(old, session.recorded, p, now, longPress)
            return next to View.Replay(view)
        }
        Session.Waiting -> return ToyState() to View.Waiting
        is Session.OffTrack -> {
            val previous = if (old.sessionKey == null) old.offPage else OffPage.PODIUM
            val page = if (!longPress) previous else when (previous) {
                OffPage.PODIUM -> OffPage.COUNTDOWN
                OffPage.COUNTDOWN -> OffPage.PODIUM
            }
            val view = when (page) {
                OffPage.PODIUM -> View.Podium(session.podium.take(3).map { label(it, p) })
                OffPage.COUNTDOWN -> View.Countdown(session.next)
            }
            return ToyState(offPage = page) to view
        }
        is Session.Live -> {
            var s = if (old.sessionKey == session.key) old else ToyState(sessionKey = session.key)
            val ranked = session.drivers.filter { it.position != null }.sortedBy { it.position }
            val byId = session.drivers.associateBy { it.id }
            val top = if (p.includeTop3) ranked.take(3) else emptyList()
            val ring = (top + p.favoriteIds.mapNotNull(byId::get)).distinctBy { it.id }
                .ifEmpty { ranked.take(1).ifEmpty { session.drivers.take(1) } }
            val timeout = p.returnSeconds.coerceIn(5, 120) * 1000L
            val expired = s.lastPressAt?.let { now - it >= timeout } == true
            if (expired || ring.none { it.id == s.selectedId }) {
                s = s.copy(selectedId = null, lastPressAt = null, revealUntil = 0)
            }
            if (p.density == Density.FULL) s = s.copy(revealUntil = 0)
            val base = ring.firstOrNull { it.id == s.selectedId } ?: ring.firstOrNull()
            val alert = session.alerts.filter { session.fresh && p.shows(it.kind) }.minByOrNull { it.kind.ordinal }
            if (s.alertId != alert?.episodeId) {
                s = s.copy(alertId = alert?.episodeId, blinkUntil = if (alert != null) now + 2000 else 0)
            }
            if (longPress && alert == null && session.fresh && base != null && ring.size > 1) {
                val next = ring[(ring.indexOf(base) + 1) % ring.size]
                s = s.copy(selectedId = next.id, lastPressAt = now,
                    revealUntil = if (p.density == Density.MINIMAL) now + 2000 else 0)
            }
            val driver = ring.firstOrNull { it.id == s.selectedId } ?: ring.firstOrNull()
            val view = when {
                !session.fresh -> View.Stale
                alert != null -> View.Warning(alert.kind, now < s.blinkUntil)
                driver == null -> View.NoDriver
                p.density == Density.FULL -> View.Full(driver.position, label(driver, p), session.progress)
                now < s.revealUntil -> View.Identifier(label(driver, p))
                else -> View.Position(driver.position)
            }
            return s to view
        }
    }
}

private fun label(driver: Driver, p: UserPreferences): String = when (p.idFormat) {
    IdFormat.ACRONYM -> driver.code ?: driver.number?.toString() ?: "---"
    IdFormat.NUMBER -> driver.number?.toString() ?: driver.code ?: "---"
}
