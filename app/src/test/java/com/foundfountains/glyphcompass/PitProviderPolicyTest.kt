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

    @Test fun directTimingMergesNestedDeltasSparseArraysAndKeyframes() {
        fun json(text: String) = Json.parseToJsonElement(text)
        val base = json("""{"Lines":{"16":{"Position":"2","Sectors":[{"Value":"a"},{"Value":"b"}]},"44":{"Position":"1"}}}""")
        val patch = json("""{"Lines":{"16":{"Sectors":{"1":{"Stopped":true},"3":{"Value":"d"}}}}}""")
        val merged = mergeF1Timing(base, patch)
        assertEquals(json("""{"Lines":{"16":{"Position":"2","Sectors":[{"Value":"a"},{"Value":"b","Stopped":true},null,{"Value":"d"}]},"44":{"Position":"1"}}}"""), merged)
        assertEquals(json("""{"Lines":{"16":{"Position":"1"}}}"""),
            mergeF1Timing(merged, json("""{"Lines":{"_kf":true,"16":{"Position":"1"}}}""")))
        assertEquals(json("""{"Lines":null}"""), mergeF1Timing(merged, json("""{"Lines":null}""")))
    }

    @Test fun directSignalRParsesBatchedRecordsAndRejectsProtocolErrors() {
        val parser = F1SignalRParser()
        val at = Instant.parse("2026-11-28T14:30:01Z")
        val parsed = parser.parse(listOf("{}", """{"type":6}""", """{"type":3,"invocationId":"1","result":{}}""",
            """{"type":1,"target":"feed","arguments":["TimingData",{},"$at"]}""").joinToString("\u001e", postfix = "\u001e"))
        val empty = Json.parseToJsonElement("{}").jsonObject
        assertEquals(listOf(SignalRMessage.Handshake, SignalRMessage.Ping, SignalRMessage.Snapshot(empty),
            SignalRMessage.Delta("TimingData", empty, at)), parsed)
        assertThrows(java.io.IOException::class.java) { parser.parse("""{"type":7}""" + '\u001e') }
        assertThrows(java.io.IOException::class.java) { F1SignalRParser().parse("""{"error":"bad handshake"}""" + '\u001e') }
        assertThrows(java.io.IOException::class.java) { F1SignalRParser().parse("{}") }
    }

    @Test fun qualifyingIntermissionDoesNotEndTheSessionOrBlockFreshTiming() {
        fun json(text: String) = Json.parseToJsonElement(text).jsonObject
        val now = Instant.parse("2026-11-28T18:28:00Z")
        val state = F1DirectState()
        val initial = state.accept(SignalRMessage.Snapshot(json("""{
            "SessionInfo":{"Key":7,"Name":"Qualifying","StartDate":"2026-11-28T18:00:00","GmtOffset":"00:00:00","SessionStatus":"Finished"},
            "SessionStatus":{"Status":"Finished"},
            "TimingData":{"SessionPart":1,"Lines":{"16":{"Position":"2"}}},
            "RaceControlMessages":{"Messages":[{"Utc":"2026-11-28T18:18:00Z","Message":"SESSION FINISHED"}]}
        }""")), now, emptyList())!!
        assertTrue(initial.state.started)
        assertFalse(initial.state.finished)
        fun delta(topic: String, patch: String) = state.accept(SignalRMessage.Delta(topic, json(patch), now), now, emptyList())!!
        assertFalse(delta("SessionStatus", """{"Status":"Started"}""").state.finished)
        val resumed = delta("TimingData", """{"SessionPart":2,"Lines":{"16":{"Position":"1"}}}""")
        assertEquals(now, resumed.evidenceAt)
        assertTrue(canResumeCachedQualifying(resumed.window, initial.window, fresh = true))
        assertFalse(canResumeCachedQualifying(resumed.window, initial.window, fresh = false))
        assertFalse(canResumeCachedQualifying(resumed.window, initial.window.copy(round = 8), fresh = true))
        assertFalse(delta("SessionStatus", """{"Status":"Finished"}""").state.finished)
        delta("SessionStatus", """{"Status":"Started"}""")
        delta("TimingData", """{"SessionPart":3}""")
        assertTrue(delta("SessionStatus", """{"Status":"Finished"}""").state.finished)
    }

    @Test fun directStateFiltersPreviousSessionAndTracksStandingsAlertsAndFinish() {
        fun json(text: String) = Json.parseToJsonElement(text).jsonObject
        val start = Instant.parse("2026-11-28T14:30:00Z")
        val now = start.plusSeconds(30)
        val state = F1DirectState()
        val snapshot = SignalRMessage.Snapshot(json("""{
            "SessionInfo":{"Key":7,"Name":"Race","StartDate":"2026-11-28T17:30:00","GmtOffset":"03:00:00","SessionStatus":"Started"},
            "DriverList":{"16":{"Tla":"LEC","FirstName":"Charles","LastName":"Leclerc"}},
            "TimingData":{"Lines":{"16":{"Position":"2"}}},
            "ExtrapolatedClock":{"Utc":"2026-11-28T14:30:05Z","Extrapolating":true},
            "RaceControlMessages":{"Messages":[{"Utc":"2026-11-28T14:29:59","Flag":"CHEQUERED","Scope":"Track"}]}
        }"""))
        assertNull(state.accept(snapshot, start.minusSeconds(1), emptyList()))
        val initial = state.accept(snapshot, now, emptyList())!!
        assertEquals(start.toEpochMilli(), initial.window.start)
        assertEquals(listOf(Driver("name:charles-leclerc", "LEC", 16, 2)), initial.drivers)
        assertFalse(initial.state.finished)
        fun delta(topic: String, patch: String, at: Instant = now) = state.accept(SignalRMessage.Delta(topic, json(patch), at), now, emptyList())
        assertNull(delta("TimingData", """{"Lines":{"16":{"Position":99}}}""", start.minusSeconds(1)))
        assertEquals(1, delta("TimingData", """{"Lines":{"16":{"Position":"1"}}}""")!!.drivers.single().position)
        assertEquals(start.plusSeconds(5), initial.evidenceAt)
        assertTrue(initial.hasRunningClock)
        assertFalse(delta("ExtrapolatedClock", """{"Utc":"$now","Extrapolating":false}""")!!.hasRunningClock)
        val vsc = delta("RaceControlMessages", """{"Messages":{"1":{"Utc":"$now","Category":"SafetyCar","Message":"VIRTUAL SAFETY CAR DEPLOYED"}}}""")!!
        assertEquals(listOf(Critical.VSC), vsc.state.alerts.map { it.kind })
        val finished = delta("SessionStatus", """{"Status":"Finalised"}""")!!
        assertTrue(finished.state.finished)
        assertTrue(finished.state.alerts.isEmpty())
        val afterWindow = start.plusSeconds(6 * 3600)
        assertNull(F1DirectState().accept(snapshot, afterWindow, emptyList()))
        assertTrue(state.accept(SignalRMessage.Delta("SessionStatus", json("""{"Status":"Finalised"}"""), afterWindow),
            afterWindow, emptyList())!!.state.finished)
        val next = delta("SessionInfo", """{"Key":8,"Name":"Practice 1","StartDate":"2026-11-28T17:30:10","GmtOffset":"03:00:00"}""")!!
        assertFalse(next.state.finished)
        assertTrue(next.drivers.isEmpty())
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

    @Test fun publishedPracticeFetchUsesTheExactMeetingAndSession() = kotlinx.coroutines.runBlocking {
        val window = Window(2026, 22, RaceKind.FP2, 0)
        val calls = mutableListOf<String>()
        val provider = F1PublishedResults(get = { url ->
            calls += url
            if (calls.size == 1) """
                <a href="/en/results/2026/races/1300/las-vegas/race-result">Las Vegas</a>
                <a href="/en/results/2026/races/1301/qatar/race-result">Qatar</a>
            """ else """
                <table><thead><tr><th>Pos.</th><th>No.</th><th>Driver</th></tr></thead><tbody>
                <tr><td>1</td><td>12</td><td><span class="max-lg:hidden">Kimi</span>
                <span class="max-md:hidden">Antonelli</span><span class="md:hidden">ANT</span></td></tr>
                <tr><td>NC</td><td>44</td><td><span class="max-lg:hidden">Lewis</span>
                <span class="max-md:hidden">Hamilton</span><span class="md:hidden">HAM</span></td></tr>
                </tbody></table>
            """
        }, venue = { listOf("Qatar", "Lusail") })
        val result = provider.classification(window)!!
        assertEquals("https://www.formula1.com/en/results/2026/races/1301/qatar/practice/2", calls.last())
        assertEquals(window, result.window)
        assertEquals(Driver("name:kimi-antonelli", "ANT", 12, 1), result.drivers.first())
        assertNull(result.drivers.last().position)
        assertTrue(publishedDrivers("<table><tr><td>No results available</td></tr></table>").isEmpty())
    }

    @Test fun missingPracticeResultDoesNotReuseRacePodium() {
        val race = Window(2026, 1, RaceKind.RACE, 1)
        val practice = Window(2026, 2, RaceKind.FP1, race.end + 1)
        val cache = PitCache(windows = listOf(race, practice), classifications = listOf(Classification(race.id, PitDemo.drivers)))
        assertEquals(PitDemo.drivers, cache.offTrack(race.end).podium)
        assertTrue(cache.offTrack(practice.end).podium.isEmpty())
    }
}
