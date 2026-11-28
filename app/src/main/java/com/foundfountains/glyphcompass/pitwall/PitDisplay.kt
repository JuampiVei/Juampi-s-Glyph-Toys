package com.foundfountains.glyphcompass.pitwall

/** The only display model used by the companion and the active Toy. */
internal data class PitDisplay(
    val favoriteId: String? = null,
    val label: String? = null,
    val position: Int? = null,
    val live: Boolean = false,
    val canCycle: Boolean = false,
    val alert: Critical? = null,
    val source: PitDisplaySource = PitDisplaySource.NONE,
    val sessionKind: RaceKind? = null
) {
    val rankLabel get() = position?.let { "P$it" } ?: "—"
}

internal enum class PitDisplaySource { NONE, LIVE, LIVE_WITHOUT_RANK, LAST_SESSION, PUBLISHED, REPLAY }

internal fun favoriteDisplay(
    preferences: UserPreferences,
    result: Classification?,
    roster: List<Driver>,
    window: Window?,
    feed: Feed,
    elapsed: Long,
    lastSession: SessionResult? = null
): PitDisplay {
    val p = preferences.normalized()
    val id = p.selectedFavoriteId
    val live = feed.session?.takeIf {
        window != null && feed.window == window && it.fresh && feed.isFresh(elapsed)
    }
    val inProgress = window != null && feed.window == window && feed.started && feed.status != FeedStatus.FINISHED
    val source = when {
        live != null -> PitDisplaySource.LIVE
        inProgress -> PitDisplaySource.LIVE_WITHOUT_RANK
        lastSession != null && (result == null || !lastSession.window.precedesPublishedRace(result.windowId)) -> PitDisplaySource.LAST_SESSION
        result != null -> PitDisplaySource.PUBLISHED
        else -> PitDisplaySource.NONE
    }
    val drivers = when (source) {
        PitDisplaySource.LIVE -> live!!.drivers
        PitDisplaySource.LAST_SESSION -> lastSession!!.drivers
        PitDisplaySource.PUBLISHED -> result!!.drivers
        else -> emptyList()
    }
    val selected = drivers.firstOrNull { canonicalDriverId(it.id) == id }
    val label = id?.let { selected?.code ?: roster.firstOrNull { driver -> canonicalDriverId(driver.id) == id }?.code
        ?: id.substringAfter(':') }
    val alert = live?.alerts?.filter { p.shows(it.kind) }?.minByOrNull { it.kind.ordinal }?.kind
    val sessionKind = when (source) {
        PitDisplaySource.LIVE, PitDisplaySource.LIVE_WITHOUT_RANK -> window?.kind
        PitDisplaySource.LAST_SESSION -> lastSession?.window?.kind
        PitDisplaySource.PUBLISHED -> RaceKind.RACE
        else -> null
    }
    return PitDisplay(id, label, selected?.position?.takeIf { it > 0 }, live != null,
        p.favoriteIds.size > 1, alert, source, sessionKind)
}

private fun Window.precedesPublishedRace(id: String): Boolean {
    val parts = id.split('/')
    if (parts.size != 3 || parts[2] != RaceKind.RACE.name || round <= 0) return false
    val publishedSeason = parts[0].toIntOrNull() ?: return false
    val publishedRound = parts[1].toIntOrNull() ?: return false
    return season < publishedSeason || season == publishedSeason &&
        (round < publishedRound || round == publishedRound && kind != RaceKind.RACE)
}

internal fun replayDisplay(preferences: UserPreferences, session: Session.Live): PitDisplay {
    val p = preferences.normalized()
    val id = p.selectedFavoriteId
    val selected = session.drivers.firstOrNull { canonicalDriverId(it.id) == id }
    val alert = session.alerts.filter { p.shows(it.kind) }.minByOrNull { it.kind.ordinal }?.kind
    return PitDisplay(id, selected?.code ?: id?.substringAfter(':'), selected?.position, false,
        p.favoriteIds.size > 1, alert, PitDisplaySource.REPLAY)
}
