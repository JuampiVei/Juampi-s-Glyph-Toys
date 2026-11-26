package com.foundfountains.glyphcompass

import com.foundfountains.glyphcompass.fountain.data.repository.FountainRequestPolicy
import com.foundfountains.glyphcompass.service.CompassOwnership
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompassReliabilityTest {
    @Test
    fun manualRefreshNeverBypassesMinimumIntervalOrServerBackoff() {
        val policy = FountainRequestPolicy()
        assertTrue(policy.canRequest(0, true, true, 0f))
        policy.recordAttempt(0)
        assertFalse(policy.canRequest(4_999, true, true, 0f))
        assertTrue(policy.canRequest(5_000, true, true, 0f))
        policy.deferUntil(30_000)
        assertFalse(policy.canRequest(29_999, true, false, 100f))
        assertFalse(policy.canRequest(29_999, false, false, 100f))
        assertTrue(policy.canRequest(30_000, true, true, 0f))
    }

    @Test
    fun emptyResultsAndFailedAttemptsStillHaveACooldown() {
        val policy = FountainRequestPolicy()
        // Attempts are recorded before the request, independently of its outcome.
        policy.recordAttempt(1_000)
        assertFalse(policy.canRequest(10_999, false, false, 100f))
        assertTrue(policy.canRequest(11_000, false, false, 0f))
        policy.recordAttempt(11_000)
        assertFalse(policy.canRequest(11_001, false, false, 100f))
    }

    @Test
    fun automaticRefreshNeedsBothDisplacementAndElapsedTimeWithCachedFountain() {
        val policy = FountainRequestPolicy()
        policy.recordAttempt(0)
        assertFalse(policy.canRequest(9_999, false, true, 15f))
        assertFalse(policy.canRequest(10_000, false, true, 14.9f))
        assertTrue(policy.canRequest(10_000, false, true, 15f))
        assertTrue(policy.canRequest(5_000, true, true, 0f))
    }

    @Test
    fun shorterBackoffCannotOverrideAnExistingLongerOne() {
        val policy = FountainRequestPolicy()
        policy.deferUntil(60_000)
        policy.deferUntil(10_000)
        assertFalse(policy.canRequest(59_999, true, false, 100f))
        assertTrue(policy.canRequest(60_000, true, false, 100f))
    }

    @Test
    fun appClosesWhileToyActiveThenToyEnds() {
        val ownership = CompassOwnership()
        assertFalse(ownership.shouldRun)
        ownership.showApp()
        ownership.startToy()
        ownership.hideApp()
        assertTrue(ownership.shouldRun)
        assertFalse(ownership.appVisible)
        ownership.endToy()
        assertFalse(ownership.shouldRun)
    }

    @Test
    fun toyEndsWhileAppVisibleAndUnbindDoesNotStopAppTracking() {
        val ownership = CompassOwnership()
        ownership.startToy()
        ownership.showApp()
        ownership.endToy()
        assertTrue(ownership.shouldRun)
        ownership.hideApp()
        assertFalse(ownership.shouldRun)
    }

    @Test
    fun stopOverridesBothOwnersUntilExplicitRestart() {
        val ownership = CompassOwnership()
        ownership.showApp()
        ownership.startToy()
        ownership.stopByUser()
        assertFalse(ownership.shouldRun)
        ownership.showApp()
        assertFalse(ownership.shouldRun)
        ownership.startByUser()
        assertTrue(ownership.shouldRun)
        ownership.stopByUser()
        ownership.hideApp()
        assertFalse(ownership.shouldRun)
        ownership.startToy()
        assertTrue(ownership.shouldRun)
    }

    @Test
    fun repeatedAppAndToyLifecycleEventsAreIdempotent() {
        val ownership = CompassOwnership()
        repeat(5) {
            ownership.showApp()
            ownership.showApp()
            assertTrue(ownership.shouldRun)
            ownership.startToy()
            ownership.startToy()
            ownership.hideApp()
            assertTrue(ownership.shouldRun)
            ownership.endToy()
            ownership.endToy()
            assertFalse(ownership.shouldRun)
        }
    }
}
