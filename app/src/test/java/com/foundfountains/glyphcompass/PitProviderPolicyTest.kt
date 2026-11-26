package com.foundfountains.glyphcompass

import com.foundfountains.glyphcompass.pitwall.*
import java.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class PitProviderPolicyTest {
    @Test fun publishedUtcOnlyAndBoundedWindow() {
        val race = Json.parseToJsonElement("""{
          "season":"2026","round":"3","date":"2026-03-29","time":"13:00:00Z",
          "FirstPractice":{"date":"2026-03-27"},
          "Qualifying":{"date":"2026-03-28","time":"14:00:00Z"}
        }""").jsonObject
        val windows = jolpicaWindows(race)
        assertEquals(setOf(RaceKind.QUALIFYING, RaceKind.RACE), windows.map { it.kind }.toSet())
        val main = windows.first { it.kind == RaceKind.RACE }
        assertEquals(Instant.parse("2026-03-29T13:00:00Z").toEpochMilli(), main.start)
        assertFalse(main.contains(main.start - 1))
        assertTrue(main.contains(main.start))
        assertFalse(main.contains(main.end))
        assertNull(PitCache(windows).candidate(main.end))
    }

    @Test fun controlOrderingLocalFlagsAndRedResumption() {
        fun row(s: Long, flag: String = "", scope: String = "TRACK", msg: String = "", category: String = "FLAG") =
            Control(Instant.EPOCH.plusSeconds(s), category, flag, scope, msg, null)
        val green = row(1, "GREEN", msg = "GREEN LIGHT - PIT EXIT OPEN")
        val local = row(2, "RED", scope = "SECTOR")
        val sc = row(3, msg = "SAFETY CAR DEPLOYED", category = "SAFETYCAR")
        val red = row(5, "RED")
        val duplicate = row(6, "RED")
        val resume = row(7, "GREEN", msg = "SESSION RESUMED")
        val finish = row(8, "CHEQUERED")
        assertFalse(interpretControl(listOf(local)).started)
        assertFalse(interpretControl(listOf(green), RaceKind.RACE).started)
        assertTrue(interpretControl(listOf(green, row(2, msg = "SESSION STARTED")), RaceKind.RACE).started)
        assertTrue(interpretControl(listOf(green, local)).alerts.isEmpty())
        val suspended = interpretControl(listOf(duplicate, red, green, sc))
        assertTrue(suspended.started)
        assertFalse(suspended.finished)
        assertEquals(interpretControl(listOf(green, red)).alerts, suspended.alerts)
        assertTrue(interpretControl(listOf(resume, red, green)).alerts.isEmpty())
        assertTrue(interpretControl(listOf(finish, red, green)).finished)
    }

    @Test fun staleAndRetriesAreBounded() {
        val feed = Feed(receivedElapsed = 100, status = FeedStatus.LIVE)
        assertTrue(feed.isFresh(60_099))
        assertFalse(feed.isFresh(60_100))
        assertFalse(feed.copy(status = FeedStatus.UNAUTHENTICATED).isFresh(100))
        assertEquals(120_000L, retryDelayMillis("120", 0, 0))
        assertEquals(120_000L, retryDelayMillis("Thu, 1 Jan 1970 00:02:00 GMT", 0, 0))
        assertEquals(300_000L, retryDelayMillis(null, 99, 0))
    }

    @Test fun missingPracticeResultDoesNotReuseRacePodium() {
        val race = Window(2026, 1, RaceKind.RACE, 1)
        val practice = Window(2026, 2, RaceKind.FP1, race.end + 1)
        val cache = PitCache(windows = listOf(race, practice), classifications = listOf(Classification(race.id, PitDemo.drivers)))
        assertEquals(PitDemo.drivers, cache.offTrack(race.end).podium)
        assertTrue(cache.offTrack(practice.end).podium.isEmpty())
    }
}
