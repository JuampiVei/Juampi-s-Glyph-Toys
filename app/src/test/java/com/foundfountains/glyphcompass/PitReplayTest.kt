package com.foundfountains.glyphcompass

import com.foundfountains.glyphcompass.pitwall.*
import java.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import okhttp3.ResponseBody.Companion.toResponseBody

class PitReplayTest {
    private val start = Instant.parse("2024-03-02T15:00:00Z")
    private val now = start.plusSeconds(172_800)
    private val race = HistoricalSession(9472, "Race", "Bahrain", start, start.plusSeconds(7200))
    private val drivers = listOf(Driver("a", "AAA", 1, null), Driver("b", "BBB", 2, null))

    @Test fun catalogRejectsUnfinishedAndCancelledSessions() = runBlocking {
        val provider = OpenF1Archive { raw ->
            val url = raw.toHttpUrl()
            assertEquals("/v1/sessions", url.encodedPath)
            assertEquals(setOf("year", "date_end<"), url.queryParameterNames)
            assertEquals(historyCutoff(now).toString(), url.queryParameter("date_end<"))
            Json.parseToJsonElement("""[
                {"session_key":9472,"session_name":"Race","country_name":"Bahrain","date_start":"$start","date_end":"${race.end}"},
                {"session_key":1,"session_name":"Race","date_start":"$now","date_end":"${now.plusSeconds(60)}"},
                {"session_key":2,"session_name":"Race","is_cancelled":true,"date_start":"$start","date_end":"${race.end}"},
                {"session_key":3,"session_name":"Race","date_start":"$start"}
            ]""")
        }
        assertEquals(listOf(race), provider.sessions(2024, now))
        assertTrue(race.label.contains("2024-03-02 UTC · Bahrain · Race"))
    }

    @Test fun downloadIsBoundedAndReplayUsesPublishedOrderNotClassification() = runBlocking {
        val paths = mutableListOf<String>()
        val provider = OpenF1Archive { raw ->
            val url = raw.toHttpUrl()
            paths += url.encodedPath
            assertEquals("9472", url.queryParameter("session_key"))
            if (url.encodedPath != "/v1/drivers") {
                assertEquals(setOf("session_key", "date>", "date<"), url.queryParameterNames)
                assertEquals(race.end.plusMillis(1).toString(), url.queryParameter("date<"))
            }
            Json.parseToJsonElement(when (url.encodedPath) {
                "/v1/drivers" -> """[{"session_key":9472,"driver_number":1,"first_name":"Max","last_name":"Verstappen","name_acronym":"VER"}]"""
                "/v1/position" -> """[{"session_key":9472,"driver_number":1,"date":"$start","position":4},{"session_key":1,"driver_number":1,"date":"$start","position":1}]"""
                else -> "[]"
            })
        }
        val downloaded = requireNotNull(provider.download(race, now, listOf(Driver("j:verstappen", "VER", 1, 1))))
        assertEquals(listOf("/v1/drivers", "/v1/position", "/v1/race_control"), paths)
        assertEquals(Driver("j:verstappen", "VER", 1, 4), downloaded.frame(0).recorded.drivers.single())
        assertNull(downloaded.frame(0).recorded.progress)
        paths.clear()
        assertTrue(runCatching { provider.download(race, race.end, emptyList()) }.isFailure)
        assertTrue(paths.isEmpty())
    }

    @Test fun emptyStopsDownloadAndRateLimitPropagatesWithoutRetry() = runBlocking {
        var requests = 0
        assertNull(OpenF1Archive { requests++; Json.parseToJsonElement("[]") }.download(race, now, emptyList()))
        assertEquals(1, requests)
        val failure = runCatching {
            OpenF1Archive { requests++; throw HttpException(Response.error<Any>(429, "".toResponseBody())) }
                .download(race, now, emptyList())
        }.exceptionOrNull() as HttpException
        assertEquals(429, failure.code())
        assertEquals(2, requests)
    }

    @Test fun timelineUsesOnlyPastEvidenceAndKeepsReplayMarkerDuringAlerts() {
        fun sample(s: Long, driver: Int, rank: Int) = PositionSample(start.plusSeconds(s), driver, rank)
        fun event(s: Long, flag: String, msg: String, lap: Int) =
            Control(start.plusSeconds(s), if (flag.isEmpty()) "SAFETYCAR" else "FLAG", flag, "TRACK", msg, lap)
        val timeline = requireNotNull(ReplayTimeline.build(race, drivers,
            listOf(sample(80, 1, 1), sample(0, 1, 2), sample(4, 2, 1)), listOf(
                event(60, "RED", "RED FLAG", 9), event(15, "", "SAFETY CAR DEPLOYED", 2),
                event(30, "", "VIRTUAL SAFETY CAR DEPLOYED", 4), event(70, "GREEN", "SESSION RESUMED", 9))))
        assertEquals(3000L, timeline.timeAt(500, 600, ReplaySpeed.X30))
        assertEquals(0L, timeline.timeAt(500, 400, ReplaySpeed.X30))
        assertEquals(timeline.durationMs, timeline.timeAt(0, 50_000, ReplaySpeed.X60))
        assertNull(timeline.frame(0).recorded.drivers[1].position)
        assertEquals(2, timeline.frame(79_999).recorded.drivers[0].position)
        assertEquals(1, timeline.frame(80_000).recorded.drivers[0].position)
        assertEquals(Critical.SC, timeline.frame(15_000).recorded.alerts.single().kind)
        assertEquals(Critical.VSC, timeline.frame(30_000).recorded.alerts.single().kind)
        assertEquals(Critical.RED, timeline.frame(60_000).recorded.alerts.single().kind)
        assertTrue(timeline.frame(70_000).recorded.alerts.isEmpty())
        assertEquals(Progress.Laps(9, null), timeline.frame(70_000).recorded.progress)
        val prefs = UserPreferences(includeTop3 = false, favoriteIds = listOf("a", "b"))
        val (_, revealed) = step(ToyState(), timeline.frame(5000), prefs, 500, longPress = true)
        assertEquals(View.Replay(View.Identifier("BBB")), revealed)
        val (_, warning) = step(ToyState(), timeline.frame(60_000), prefs, 600)
        val pixels = PitMatrix.render(warning, start, warningOn = false)
        assertTrue(pixels.take(12 * PitMatrix.SIZE).all { it == 0 })
        assertTrue(pixels.drop(12 * PitMatrix.SIZE).any { it != 0 })
    }

    @Test fun paidLiveRequiresBothIndependentInputs() {
        assertFalse(PaidAccess().allowed)
        assertFalse(PaidAccess(hasToken = true).allowed)
        assertFalse(PaidAccess(optedIn = true).allowed)
        assertTrue(PaidAccess(optedIn = true, hasToken = true).allowed)
    }
}
