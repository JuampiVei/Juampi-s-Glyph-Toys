package com.foundfountains.glyphcompass

import com.foundfountains.glyphcompass.pitwall.*
import java.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class PitDisplayTest {
    private val a = Driver("name:driver-a", "AAA", 1, 8)
    private val b = Driver("name:driver-b", "BBB", 2, 12)
    private val other = Driver("name:other", "OTH", 3, 1)
    private val race = Classification("2026/1/RACE", listOf(a, b, other))
    private val window = Window(2026, 2, RaceKind.QUALIFYING, 0)
    private val prefs = UserPreferences(favoriteIds = listOf(b.id, a.id), includeTop3 = true, returnSeconds = 5)
    private val live = Feed(window, Session.Live("qualifying", true, listOf(a.copy(position = 3), other),
        Progress.Laps(10, 20), listOf(Alert("flag", Critical.RED))), 100L, FeedStatus.LIVE)

    private fun frame(p: UserPreferences = prefs, feed: Feed = live, elapsed: Long = 100L,
        active: Window? = window, result: Classification? = race) =
        favoriteDisplay(p, result, listOf(a, b, other), active, feed, elapsed)

    @Test fun bothSurfacesKeepTheSameStableSelectionAcrossDataAndOrderChanges() {
        fun appHold(p: UserPreferences) = p.nextFavorite()
        fun glyphHold(p: UserPreferences) = p.nextFavorite()
        val afterApp = appHold(prefs)
        val reordered = afterApp.copy(favoriteIds = listOf(a.id, b.id))
        assertEquals(a.id, frame(reordered).favoriteId)
        assertEquals(3, frame(reordered).position)
        assertEquals(8, frame(reordered, elapsed = 100L + FRESH_MS).position)
        val afterGlyph = glyphHold(reordered)
        assertEquals(b.id, frame(afterGlyph).favoriteId)
        assertEquals(a.id, glyphHold(afterGlyph).selectedFavoriteId)
        assertEquals(b.id, frame(reordered.copy(favoriteIds = listOf(b.id))).favoriteId)
        assertNull(frame(UserPreferences()).position)
        assertNull(frame(UserPreferences()).favoriteId)
        assertFalse(frame(UserPreferences()).canCycle)
    }

    @Test fun onlyConfirmedFreshSessionCanShowLiveAndMissingFavoriteIsNotSubstituted() {
        assertTrue(frame().live)
        assertEquals(RaceKind.QUALIFYING, frame().sessionKind)
        assertNull(frame().position) // Other drivers are live, but never use B's historical rank here.
        assertEquals("BBB", frame().label)
        val fallbacks = listOf(frame(elapsed = 100L + FRESH_MS), frame(elapsed = 99), frame(active = null),
            frame(active = window.copy(round = 3)), frame(feed = live.copy(session = live.session!!.copy(fresh = false))),
            frame(feed = live.copy(session = null))) + FeedStatus.entries.filter { it != FeedStatus.LIVE }
            .map { frame(feed = live.copy(status = it)) }
        fallbacks.forEach { assertFalse(it.live); assertEquals(12, it.position) }
        assertNull(frame(active = null, result = race.copy(drivers = listOf(other))).position)
        assertNull(frame(active = null, result = null).position)
    }

    @Test fun showsLastCompletedSessionUntilTheNextSessionActuallyStarts() {
        val previous = SessionResult(window.copy(kind = RaceKind.FP3), listOf(b.copy(position = 4)))
        fun project(feed: Feed, published: Classification? = race) =
            favoriteDisplay(prefs, published, listOf(b), window, feed, 100L, previous)
        listOf(Feed(), Feed(window, status = FeedStatus.WAITING), Feed(status = FeedStatus.UNAVAILABLE)).forEach {
            assertEquals(4, project(it).position)
            assertEquals(PitDisplaySource.LAST_SESSION, project(it).source)
            assertEquals(RaceKind.FP3, project(it).sessionKind)
            assertFalse(project(it).live)
        }
        val started = Feed(window, status = FeedStatus.STALE, started = true)
        assertNull(project(started).position)
        assertEquals(PitDisplaySource.LIVE_WITHOUT_RANK, project(started).source)
        assertEquals(RaceKind.QUALIFYING, project(started).sessionKind)
        val published = project(Feed(), race.copy(windowId = "2026/2/RACE"))
        assertEquals(PitDisplaySource.PUBLISHED, published.source)
        assertEquals(RaceKind.RACE, published.sessionKind)
        assertNull(frame(active = null, result = null).sessionKind)
    }

    @Test fun antonelliFavoriteMatchesOldAndNewProviderIdsWithoutDuplicates() {
        val old = "name:andrea-kimi-antonelli"
        val canonical = "name:kimi-antonelli"
        val antonelli = Driver(canonical, "ANT", 12, 1)
        val favorites = prefs.copy(favoriteIds = listOf(b.id, old, canonical), selectedFavoriteId = old)
        assertEquals(listOf(b.id, canonical), favorites.normalized().favoriteIds)
        assertEquals(canonical, favorites.normalized().selectedFavoriteId)
        assertEquals(canonical, stableName("Andrea Kimi", "Antonelli"))
        val saved = SessionResult(window.copy(kind = RaceKind.FP3), listOf(antonelli))
        assertEquals(1, favoriteDisplay(favorites, race, emptyList(), null, Feed(), 0L, saved).position)
        val published = race.copy(drivers = listOf(antonelli.copy(id = old, position = 4)))
        assertEquals(4, frame(favorites, active = null, result = published).position)
    }

    @Test fun savedResultRejectsOlderSnapshotsAndIncompleteCorrections() {
        val result = SessionResult(window, listOf(b, a))
        assertEquals(result, newerSessionResult(result, result.copy(window = window.copy(start = -1))))
        assertEquals(result, newerSessionResult(result, result.copy(drivers = listOf(b))))
        assertEquals(result, newerSessionResult(result, result.copy(window = window.copy(start = 1), drivers = emptyList())))
        val next = result.copy(window = window.copy(start = 1), drivers = listOf(b.copy(position = 2)))
        assertEquals(next, newerSessionResult(result, next))
        val cache = PitCache(lastSession = result)
        assertEquals(cache, pitJson.decodeFromString(PitCache.serializer(), pitJson.encodeToString(PitCache.serializer(), cache)))
    }

    @Test fun newerConfirmedGrandPrixWithoutClassificationDoesNotShowAnOlderFinish() {
        val cache = PitCache(latestGrandPrix = race, completedIds = listOf("2026/2/QUALIFYING"))
        assertEquals(race, cache.currentGrandPrix())
        val pending = cache.copy(completedIds = cache.completedIds + "2026/2/RACE")
        assertNull(frame(active = null, result = pending.currentGrandPrix()).position)
        assertEquals("2026/2/RACE", pending.copy(latestGrandPrix = race.copy(windowId = "2026/2/RACE"))
            .currentGrandPrix()?.windowId)
    }

    @Test fun nativeFramesKeepEveryLitPixelInsideTheDocumentedSafeArea() {
        val labels = (('A'..'Z') + ('0'..'9')).map { "$it$it$it" } + listOf("A", "44", "nor", "driver-a", null)
        for (panel in PitPanelGeometry.entries) {
            val size = panel.length
            val large = size == 25
            // Row widths independently transcribed from the official SVG; center/right and
            // bottom/center yellow references are holes in the white footprint.
            val widths = if (large) listOf(7, 11, 15, 17, 19, 21, 21, 23, 23, 25, 25, 25, 25,
                25, 25, 25, 23, 23, 21, 21, 19, 17, 15, 11, 7)
            else listOf(5, 9, 11, 11, 13, 13, 13, 13, 13, 11, 11, 9, 5)
            fun safe(x: Int, y: Int) = x in (size - widths[y]) / 2..(size + widths[y]) / 2 - 1 &&
                (x != size - 1 || y != size / 2) && (x != size / 2 || y != size - 1)
            assertEquals(if (large) 487 else 135, (0 until size * size).count { panel.contains(it % size, it / size) })
            for (pos in (1..99).toList() + listOf(null, 0, 100)) for (label in labels) {
                for (kind in listOf(null, RaceKind.FP1)) {
                    val display = PitDisplay(b.id, label, pos, live = true, sessionKind = kind)
                    val pixels = PitMatrix.render(display, panel)
                    assertEquals(size * size, pixels.size)
                    assertTrue("$panel $pos $label $kind", pixels.indices.all { pixels[it] == 0 || safe(it % size, it / size) })
                }
            }
        }
        assertNull(PitPanelGeometry.forLength(0))
        assertNull(PitPanelGeometry.forLength(15))
    }

    @Test fun rankBadgeAndLiveMarkerFitWithoutClippingOrTouching() {
        val glyphs = mapOf('P' to "75744", '1' to "26227", '9' to "75717", 'W' to "55575",
            'M' to "57555", 'X' to "55255", '-' to "00700")
        for (panel in PitPanelGeometry.entries) {
            val size = panel.length
            val large = size == 25
            for ((position, label) in listOf(1 to "X", 99 to "wmx", null to "WMX", null to null, null to "driver-a")) {
                val display = PitDisplay(b.id, label, position)
                val expected = mutableSetOf<Int>()
                fun expectLine(text: String, y: Int, scale: Int) {
                    val stride = 3 * scale + 1
                    val left = (size - text.length * stride + 1) / 2
                    text.forEachIndexed { i, char ->
                        glyphs.getValue(char).forEachIndexed { row, bits ->
                            for (col in 0..2) if ((bits - '0') and (4 shr col) != 0) {
                                for (dy in 0 until scale) for (dx in 0 until scale) {
                                    expected += (y + row * scale + dy) * size + left + i * stride + col * scale + dx
                                }
                            }
                        }
                    }
                }
                expectLine(position?.let { if (large) "P$it" else "$it" } ?: "--", if (large) 5 else 1, if (large) 2 else 1)
                expectLine(when (label) { "X" -> "X"; "wmx", "WMX" -> "WMX"; else -> "---" }, if (large) 16 else 6, 1)
                fun lit(display: PitDisplay) = PitMatrix.render(display, panel).let { p -> p.indices.filter { p[it] > 0 }.toSet() }
                assertEquals(expected, lit(display))
                val marker = if (large) setOf(17 * size + 19, 17 * size + 20, 18 * size + 19, 18 * size + 20)
                    else setOf(3 * size + 11, 4 * size + 11)
                assertEquals(expected + marker, lit(display.copy(live = true)))
                assertTrue(marker.none { i -> listOf(i, i - 1, i + 1, i - size, i + size).any(expected::contains) })
                assertEquals(expected.filter { it / size < if (large) 16 else 6 }.toSet(),
                    lit(display.copy(favoriteId = null, label = null)))
            }
        }
    }

    @Test fun practiceTagShowsTheCorrectSessionWithoutDependingOnRankOrLiveBlink() {
        val kinds = listOf(RaceKind.FP1, RaceKind.FP2, RaceKind.FP3)
        for (panel in PitPanelGeometry.entries) {
            val size = panel.length
            val large = size == 25
            val tagTop = if (large) 2 else 1
            val tagHeight = if (large) 5 else 3
            val tagLeft = (size - 11) / 2
            fun tag(pixels: IntArray) = (tagTop until tagTop + tagHeight).map { y ->
                (tagLeft until tagLeft + 11).joinToString("") { x ->
                    if (pixels[y * size + x] == 0) "." else "#"
                }
            }
            for ((index, kind) in kinds.withIndex()) {
                val digits = if (large) listOf("26227", "71747", "71717") else listOf("262", "267", "627")
                val glyphs = listOf(if (large) "74644" else "364", if (large) "75744" else "774", digits[index])
                val expected = (0 until tagHeight).map { row ->
                    glyphs.joinToString(".") { glyph ->
                        listOf(4, 2, 1).joinToString("") { bit ->
                            if (glyph[row].digitToInt() and bit == 0) "." else "#"
                        }
                    }
                }
                val practice = window.copy(kind = kind)
                fun project(feed: Feed) = frame(feed = feed, active = practice)
                val fresh = project(live.copy(window = practice, session = live.session!!.copy(alerts = emptyList())))
                val withoutRank = project(Feed(practice, status = FeedStatus.STALE, started = true))
                assertEquals(expected, tag(PitMatrix.render(fresh, panel, liveDotOn = true)))
                assertEquals(expected, tag(PitMatrix.render(fresh, panel, liveDotOn = false)))
                assertEquals(expected, tag(PitMatrix.render(withoutRank, panel)))
                val alert = fresh.copy(alert = Critical.RED)
                assertArrayEquals(PitMatrix.render(alert.copy(sessionKind = null), panel), PitMatrix.render(alert, panel))
            }
        }
    }

    @Test fun latestRaceQueryIsIndependentOfCalendarAndFallsBackAcrossNewYear() = runBlocking {
        val seen = mutableListOf<String>()
        val provider = Jolpica { url ->
            seen.add(url)
            Json.parseToJsonElement(if ("/2026/" in url) """{"MRData":{"RaceTable":{"Races":[]}}}""" else """
                {"MRData":{"RaceTable":{"Races":[{"season":"2025","round":"24","date":"2025-12-07",
                "Results":[{"position":"1","positionText":"1","Driver":{"driverId":"driver_a","givenName":"Driver","familyName":"A"}},
                {"position":"2","positionText":"R","Driver":{"driverId":"driver_b","givenName":"Driver","familyName":"B"}}]}]}}}
            """.trimIndent())
        }
        val result = provider.latestGrandPrix(Instant.parse("2026-01-10T00:00:00Z"))!!
        assertEquals(listOf("2026", "2025"), seen.map { it.substringAfter("/f1/").substringBefore('/') })
        assertTrue(seen.all { "/last/results/" in it })
        assertEquals("2025/24/RACE", result.windowId)
        assertEquals(1, result.drivers.single { it.id == a.id }.position)
        assertNull(result.drivers.single { it.id == b.id }.position)
    }
}
