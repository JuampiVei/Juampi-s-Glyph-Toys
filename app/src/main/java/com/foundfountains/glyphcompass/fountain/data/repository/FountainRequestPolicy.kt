package com.foundfountains.glyphcompass.fountain.data.repository

/** Session-local request gate. Access is serialized by the repository mutex. */
internal class FountainRequestPolicy {
    private var lastAttemptMs: Long? = null
    private var retryAtMs: Long = 0L

    fun canRequest(
        nowMs: Long,
        forceRefresh: Boolean,
        hasFountain: Boolean,
        distanceMovedMeters: Float
    ): Boolean {
        if (nowMs < retryAtMs) return false
        val elapsed = lastAttemptMs?.let { nowMs - it } ?: Long.MAX_VALUE
        // Manual refresh bypasses displacement, never the minimum request interval.
        val minimumInterval = if (forceRefresh) 5_000L else 10_000L
        if (elapsed < minimumInterval) return false
        return forceRefresh || !hasFountain || distanceMovedMeters >= 15f
    }

    fun recordAttempt(nowMs: Long) {
        lastAttemptMs = nowMs
    }

    fun deferUntil(timestampMs: Long) {
        retryAtMs = maxOf(retryAtMs, timestampMs)
    }
}
