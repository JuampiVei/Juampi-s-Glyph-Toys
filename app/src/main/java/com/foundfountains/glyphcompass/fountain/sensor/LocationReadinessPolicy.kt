package com.foundfountains.glyphcompass.fountain.sensor

/** Uses monotonic time; elapsed acquisition time alone never makes a poor fix safe. */
internal class LocationReadinessPolicy {
    private var startedAtMs: Long? = null

    fun start(nowMs: Long) {
        startedAtMs = nowMs
    }

    fun isReady(nowMs: Long, fixTimeMs: Long?, accuracyMeters: Float?): Boolean {
        val start = startedAtMs ?: return false
        if (nowMs < start) return false
        // Fused updates may arrive ~10 seconds apart and several seconds after sampling.
        if (fixTimeMs == null || fixTimeMs < start || nowMs - fixTimeMs !in 0L..30_000L) return false
        return accuracyMeters != null && accuracyMeters.isFinite() && accuracyMeters in 0f..35f
    }
}

/** Retains only accepted fixes; rejected updates never renew the retention window. */
internal class ReliableLocationSelection<T>(
    private val fixTimeMs: (T) -> Long,
    private val accuracyMeters: (T) -> Float?
) {
    private val readiness = LocationReadinessPolicy()
    private var accepted: T? = null

    fun start(nowMs: Long) {
        accepted = null
        readiness.start(nowMs)
    }

    fun select(nowMs: Long, candidate: T?): T? {
        if (candidate != null && readiness.isReady(nowMs, fixTimeMs(candidate), accuracyMeters(candidate))) {
            val previous = accepted
            if (previous == null || fixTimeMs(candidate) > fixTimeMs(previous)) {
                accepted = candidate
            }
        }
        return accepted?.takeIf {
            readiness.isReady(nowMs, fixTimeMs(it), accuracyMeters(it))
        }
    }
}
