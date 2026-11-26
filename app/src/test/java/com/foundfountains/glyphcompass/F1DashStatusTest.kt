package com.foundfountains.glyphcompass.pitwall

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import okhttp3.Headers
import org.junit.Assert.*
import org.junit.Test

class F1DashStatusTest {
    @Test fun parsesOnlyStatusMetadataFromFreeResponse() {
        val sample = decodeF1Dash("""
            {"success":true,"tier":"free","live":true,"data":{
              "session_info":{"Key":123,"Name":"Practice 1","Type":"Practice",
                              "Meeting":{"Name":"Grand Prix"},"SessionStatus":"Started"},
              "session_status":{"Status":"Started"},"feed_age_ms":1000,
              "driver_list":{"1":{"Line":2}},"positions":{"1":{"X":10,"Y":20}},"lap_count":{"CurrentLap":3}},
              "access":{"timing_data":false}}
        """.trimIndent())
        assertEquals(F1DashSample(F1DashStatus.ACTIVE, "Grand Prix · Practice 1", "Started", 1000), sample)
        assertEquals(F1DashStatus.ACTIVE, sample.statusAt(248_999))
        assertEquals(F1DashStatus.STALE, sample.statusAt(249_000))
    }

    @Test fun distinguishesInactiveMissingAgeAndErrors() {
        assertEquals(F1DashStatus.INACTIVE, decodeF1Dash("""{"success":true,"live":false,"data":null}""").statusAt(0))
        assertEquals(F1DashStatus.STALE, decodeF1Dash("""{"success":true,"live":true,"data":{"feed_age_ms":-1}}""").statusAt(0))
        for (body in listOf("not JSON", "{}", """{"success":false,"live":true}""", """{"success":true,"live":"true"}""")) {
            assertEquals(F1DashStatus.ERROR, decodeF1Dash(body).statusAt(0))
        }
    }

    @Test fun requestUsesDocumentedMethodAndHeader() {
        val request = f1DashRequest("example-test-credential")
        assertEquals("GET", request.method)
        assertEquals("https://f1dash.net/api/free/live?type=all", request.url.toString())
        assertEquals("example-test-credential", request.header("X-API-Key"))
        assertFalse(validF1DashKey("invalid\nheader"))
    }

    @Test fun spacingAllowsAtMost29AttemptsInSlidingHour() {
        val quota = F1DashQuota()
        val accepted = (0L..7_200L).map { it * 1000 }.filter { quota.reserve(it) }
        assertEquals(125_000L, accepted[1] - accepted[0])
        assertTrue(accepted.indices.all { i -> accepted.drop(i).takeWhile { it - accepted[i] < 3_600_000 }.size <= 29 })
    }

    @Test fun honorsLaterRetryAfterOrResetAndFallsBackConservatively() {
        val wall = 1_700_000_000_000L
        assertEquals(301_000L, f1DashCooldown(429,
            Headers.headersOf("Retry-After", "200", "X-RateLimit-Reset", "1700000301"), wall))
        assertEquals(300_000L, f1DashCooldown(200,
            Headers.headersOf("X-RateLimit-Remaining", "0", "X-RateLimit-Reset", "1700000300000"), wall))
        assertEquals(300_000L, f1DashCooldown(429,
            Headers.headersOf("Retry-After", "Tue, 14 Nov 2023 22:18:20 GMT"), wall))
        assertEquals(3_600_000L, f1DashCooldown(429, Headers.headersOf("Retry-After", "invalid"), wall))
        assertEquals(0L, f1DashCooldown(200, Headers.headersOf("X-RateLimit-Reset", "900"), wall))
    }

    @Test fun offlineRaceShowsAllFourSamplesAndRestoresRealReadout() {
        var elapsed = 1L
        var calls = 0
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val advance = Channel<Unit>()
        val owner = Any()
        val test = F1DashTest(scope, { elapsed }, { 1_000L + elapsed }, simulationDelay = { ms ->
            advance.receive()
            elapsed += ms
        }) { _, _ ->
            calls++
            F1DashProbe(F1DashSample(F1DashStatus.INACTIVE, "Previous real check"), stop = true)
        }
        try {
            assertTrue(test.start(owner, "key"))
            val realReadout = test.readout.value
            val cooldown = test.nextAt
            assertTrue(test.startSimulation(owner))
            assertEquals(12_001L, test.readout.value.endsAt)
            val expected = listOf(
                Triple(F1DashStatus.INACTIVE, "Not started", null),
                Triple(F1DashStatus.ACTIVE, "Started", 1_200L),
                Triple(F1DashStatus.STALE, "Started", 260_000L),
                Triple(F1DashStatus.INACTIVE, "Finished", 800L),
            )
            for ((status, sessionStatus, age) in expected) {
                val state = test.readout.value
                val sample = requireNotNull(state.sample)
                assertTrue(state.simulating)
                assertFalse(state.checking)
                assertEquals(elapsed, state.checkedElapsed)
                assertEquals(status, sample.statusAt(0))
                assertEquals("Simulated Grand Prix · Race", sample.session)
                assertEquals(sessionStatus, sample.sessionStatus)
                assertEquals(age, sample.feedAgeMs)
                assertTrue(advance.trySend(Unit).isSuccess)
            }
            assertEquals(realReadout, test.readout.value)
            assertEquals(cooldown, test.nextAt)
            assertEquals(1, calls)
        } finally { scope.cancel() }
    }

    @Test fun offlineRaceBlocksRealStartUntilOwnerStopsIt() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val owner = Any()
        val other = Any()
        val test = F1DashTest(scope, { 0L }, simulationDelay = { awaitCancellation() }) { _, _ ->
            error("Unexpected network probe")
        }
        try {
            assertTrue(test.startSimulation(owner))
            assertFalse(test.startSimulation(other))
            assertFalse(test.start(other, "key"))
            test.stop(other)
            assertTrue(test.readout.value.simulating)
            test.stop(owner)
            assertEquals(F1DashTestState(), test.readout.value)
            assertEquals(0L, test.nextAt)
            assertTrue(test.startSimulation(other))
            test.stop()
            assertEquals(F1DashTestState(), test.readout.value)
        } finally { scope.cancel() }
    }

    @Test fun closingPanelCancelsRunButNewOwnerAndKeyCannotSkipCooldown() {
        var elapsed = 10L
        var calls = 0
        var cancelled = 0
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val first = Any()
            val second = Any()
            lateinit var setCooldown: (Long) -> Unit
            val test = F1DashTest(scope, { elapsed }, { 1000 }) { _, cooldown ->
                calls++
                setCooldown = cooldown
                try { awaitCancellation() } finally { cancelled++ }
            }
            assertEquals(0, calls)
            assertTrue(test.start(first, "first"))
            assertFalse(test.startSimulation(second))
            assertFalse(test.start(second, "second"))
            test.stop(second)
            assertEquals(0, cancelled)
            test.stop(first)
            assertEquals(1, cancelled)
            assertNull(test.readout.value.endsAt)
            assertFalse(test.start(second, "second"))
            setCooldown(300_000) // Headers racing with cancellation still extend the process gate.
            elapsed += 299_999
            assertFalse(test.start(second, "second"))
            elapsed++
            assertTrue(test.start(second, "second"))
            assertEquals(2, calls)
        } finally { scope.cancel() }
    }
}
