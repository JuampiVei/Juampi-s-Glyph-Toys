package com.foundfountains.glyphcompass

import com.foundfountains.glyphcompass.pitwall.*
import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class PitWallTest {
    private val settings = UserPreferences(favoriteIds = listOf("missing", "demo-a", "demo-a"))
    private val live = PitDemo.session

    @Test fun pressRevealsForTwoSecondsAndReturnsToCurrentLeader() {
        val (first, view) = step(ToyState(), live, settings, 100, true)
        assertEquals(View.Identifier("LEC"), view)
        assertEquals(View.Identifier("LEC"), step(first, live, settings, 2099).second)
        assertEquals(View.Position(2), step(first, live, settings, 2100).second)
        val swapped = live.copy(drivers = live.drivers.map { if (it.position == 1) it.copy(position = 3) else if (it.position == 3) it.copy(position = 1) else it })
        assertEquals(View.Position(2), step(first, swapped, settings, 15099).second)
        assertEquals(View.Full(1, "RUS", live.progress), step(first, swapped, settings.copy(density = Density.FULL), 15100).second)
        val (second, secondView) = step(first, live, settings, 300, true)
        assertEquals(View.Identifier("RUS"), secondView)
        assertEquals(2300L, second.revealUntil)
    }

    @Test fun alertPriorityToggleAndDeduplication() {
        val alerts = listOf(Alert("s", Critical.SC), Alert("r", Critical.RED), Alert("v", Critical.VSC))
        val warned = live.copy(alerts = alerts)
        val (state, view) = step(ToyState(), warned, settings, 20)
        assertEquals(View.Warning(Critical.RED, true), view)
        assertEquals(state to View.Warning(Critical.RED, false), step(state, warned, settings, 2020, true))
        assertEquals(View.Warning(Critical.SC, true), step(state, warned, settings.copy(showRed = false), 2021).second)
        assertEquals(View.Warning(Critical.VSC, true), step(state, warned, settings.copy(showRed = false, showSc = false), 2021).second)
        assertEquals(View.Position(1), step(state, warned, settings.copy(showRed = false, showSc = false, showVsc = false), 2021).second)
        assertEquals(View.Stale, step(state, warned.copy(fresh = false), settings, 2021).second)
    }

    @Test fun offTrackToggleAndRendering() {
        val next = NextSession("FP1", Instant.EPOCH.plusSeconds(3600))
        val (state, view) = step(ToyState(), Session.OffTrack(emptyList(), next), settings, 0, true)
        assertEquals(View.Countdown(next), view)
        assertEquals(View.Podium(emptyList()), step(state, Session.OffTrack(emptyList(), next), settings, 1, true).second)
        val pixels = PitMatrix.render(view, Instant.EPOCH)
        assertEquals(225, pixels.size)
        assertTrue(pixels.any { it > 0 })
        assertEquals(625, PitMatrix.scale(pixels, 25).size)
        assertTrue(PitMatrix.render(View.Warning(Critical.SC, true), Instant.EPOCH, false).all { it == 0 })
    }
}
