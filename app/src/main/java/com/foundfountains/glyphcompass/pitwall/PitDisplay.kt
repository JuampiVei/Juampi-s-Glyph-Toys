package com.foundfountains.glyphcompass.pitwall

/** The only display model used by the companion and the active Toy. */
internal data class PitDisplay(
    val favoriteId: String? = null,
    val label: String? = null,
    val position: Int? = null,
    val live: Boolean = false,
    val canCycle: Boolean = false
) {
    val rankLabel get() = position?.let { "P$it" } ?: "—"
}

internal fun favoriteDisplay(
    preferences: UserPreferences,
    result: Classification?,
    roster: List<Driver>,
    window: Window?,
    feed: Feed,
    elapsed: Long
): PitDisplay {
    val p = preferences.normalized()
    val id = p.selectedFavoriteId
    val live = feed.session?.takeIf {
        window != null && feed.window == window && it.fresh && feed.isFresh(elapsed)
    }
    val drivers = if (live != null) live.drivers else result?.drivers.orEmpty()
    val selected = drivers.firstOrNull { it.id == id }
    val label = id?.let { selected?.code ?: roster.firstOrNull { driver -> driver.id == id }?.code
        ?: id.substringAfter(':') }
    return PitDisplay(id, label, selected?.position?.takeIf { it > 0 }, live != null, p.favoriteIds.size > 1)
}
