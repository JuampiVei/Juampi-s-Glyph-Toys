package com.foundfountains.glyphcompass.tuner

import kotlin.math.abs

/** Latch once the same note is in tune for 350 ms; re-arm after a meaningful excursion. */
internal class TunerFeedback {
    private var target: Int? = null
    private var stableSince: Long? = null
    private var latched = false
    private var lastPulse: Long? = null
    private var lastSample: Long? = null

    fun update(note: TunedNote?, now: Long): Boolean {
        if (lastSample?.let { now - it > 250 } == true) resetNote()
        lastSample = if (note == null) null else now
        if (note == null || note.midi != target || abs(note.cents) >= 6.0) {
            resetNote()
            target = note?.midi
        }
        if (note?.inTune != true) {
            stableSince = null
            return false
        }
        if (latched) return false
        val since = stableSince ?: now.also { stableSince = it }
        if (now - since < 350 || lastPulse?.let { now - it < 1_000 } == true) return false
        latched = true
        lastPulse = now
        return true
    }

    fun resetNote() {
        target = null
        stableSince = null
        latched = false
        lastSample = null
    }
}
