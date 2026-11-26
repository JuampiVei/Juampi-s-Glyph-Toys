package com.foundfountains.glyphcompass

import com.foundfountains.glyphcompass.fountain.sensor.LocationReadinessPolicy
import com.foundfountains.glyphcompass.fountain.sensor.ReliableLocationSelection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocationReadinessPolicyTest {
    @Test
    fun acceptsReliableFixImmediatelyButRequiresAnActiveSession() {
        val policy = LocationReadinessPolicy()
        assertFalse(policy.isReady(20_000L, 20_000L, 5f))
        policy.start(1_000L)
        assertFalse(policy.isReady(999L, 999L, 5f))
        assertTrue(policy.isReady(1_000L, 1_000L, 5f))
    }

    @Test
    fun rejectsPoorMissingAndInvalidAccuracyEvenAfterTimeout() {
        val policy = LocationReadinessPolicy().apply { start(1_000L) }
        listOf(null, 35.01f, 100f, -1f, Float.NaN, Float.POSITIVE_INFINITY).forEach {
            assertFalse("Unsafe accuracy: $it", policy.isReady(60_000L, 60_000L, it))
        }
        assertTrue(policy.isReady(60_000L, 60_000L, 35f))
        assertTrue(policy.isReady(60_000L, 60_000L, 0f))
    }

    @Test
    fun requiresRecentFixFromThisSessionAndRejectsFutureTimestamps() {
        val policy = LocationReadinessPolicy().apply { start(1_000L) }
        assertFalse(policy.isReady(11_000L, null, 5f))
        assertFalse(policy.isReady(11_000L, 999L, 5f))
        assertTrue(policy.isReady(11_000L, 1_000L, 5f))
        assertTrue(policy.isReady(31_000L, 1_000L, 5f))
        assertFalse(policy.isReady(31_001L, 1_000L, 5f))
        assertFalse(policy.isReady(11_000L, 11_001L, 5f))
    }

    @Test
    fun returnsToWaitingWhenFixQualityDegradesOrFixExpires() {
        val policy = LocationReadinessPolicy().apply { start(1_000L) }
        assertTrue(policy.isReady(11_000L, 11_000L, 5f))
        assertFalse(policy.isReady(12_000L, 12_000L, 40f))
        assertFalse(policy.isReady(41_001L, 11_000L, 5f))
        assertTrue(policy.isReady(22_000L, 22_000L, 10f))
    }

    @Test
    fun restartingSessionRestartsAcquisitionAndRejectsPreviousSessionFixes() {
        val policy = LocationReadinessPolicy().apply { start(1_000L) }
        assertTrue(policy.isReady(11_000L, 11_000L, 5f))
        policy.start(12_000L)
        assertTrue(policy.isReady(12_000L, 12_000L, 5f))
        assertFalse(policy.isReady(22_000L, 11_000L, 5f))
        assertTrue(policy.isReady(22_000L, 22_000L, 5f))
    }

    @Test
    fun acceptsObservedPhoneAccuracyAndDelayedDeliveryWithoutExpiringBetweenUpdates() {
        val policy = LocationReadinessPolicy().apply { start(1_000L) }
        assertTrue(policy.isReady(11_300L, 6_283L, 33.367f))
        assertTrue(policy.isReady(21_900L, 6_283L, 33.367f))
        assertFalse(policy.isReady(21_900L, 16_900L, 100f))
    }
    private data class Fix(val time: Long, val accuracy: Float?)

    private fun selection() = ReliableLocationSelection<Fix>({ it.time }, { it.accuracy })

    @Test
    fun retainsGoodFixThroughPoorOrMissingUpdatesWithoutRenewingItsAge() {
        val selection = selection().apply { start(1_000L) }
        val good = Fix(2_000L, 15f)
        assertEquals(good, selection.select(2_000L, good))
        assertEquals(good, selection.select(3_000L, Fix(3_000L, 40f)))
        assertEquals(good, selection.select(10_000L, null))
        assertEquals(good, selection.select(32_000L, Fix(32_000L, 100f)))
        assertNull(selection.select(32_001L, Fix(32_001L, 100f)))
    }

    @Test
    fun neverReplacesGoodFixWithOlderOrFutureResultsAndRecoversAfterExpiry() {
        val selection = selection().apply { start(1_000L) }
        val good = Fix(5_000L, 20f)
        assertEquals(good, selection.select(5_000L, good))
        assertEquals(good, selection.select(6_000L, Fix(4_000L, 5f)))
        assertEquals(good, selection.select(6_000L, Fix(7_000L, 5f)))
        assertNull(selection.select(35_001L, null))
        val recovered = Fix(36_000L, 30f)
        assertEquals(recovered, selection.select(36_000L, recovered))
    }

    @Test
    fun restartClearsRetainedLocationAndPoorInitialFixNeverStartsGuidance() {
        val selection = selection().apply { start(1_000L) }
        assertNull(selection.select(2_000L, Fix(2_000L, 40f)))
        assertEquals(Fix(3_000L, 10f), selection.select(3_000L, Fix(3_000L, 10f)))
        selection.start(4_000L)
        assertNull(selection.select(4_000L, null))
        assertNull(selection.select(4_000L, Fix(3_000L, 10f)))
        assertEquals(Fix(4_000L, 10f), selection.select(4_000L, Fix(4_000L, 10f)))
    }
}
