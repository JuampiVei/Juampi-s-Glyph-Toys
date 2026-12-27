package com.foundfountains.glyphcompass.tuner

import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt

internal enum class TuningMode(val badge: String, private vararg val strings: Int) {
    CHROMATIC("CH"),
    GUITAR("GT", 40, 45, 50, 55, 59, 64),
    BASS("BS", 28, 33, 38, 43),
    UKULELE("UK", 67, 60, 64, 69),
    VIOLIN("VI", 55, 62, 69, 76);

    fun next() = entries[(ordinal + 1) % entries.size]

    fun target(midi: Double): Int = if (strings.isEmpty()) midi.roundToInt()
        else strings.minBy { abs(it - midi) }
}

internal data class TunerConfig(val mode: TuningMode = TuningMode.CHROMATIC, val concertA: Int = 440) {
    companion object {
        val REFERENCE_RANGE = 415..466
    }
}

internal data class TunedNote(val midi: Int, val cents: Double) {
    private val pitchClass get() = midi % 12
    val letter get() = "CCDDEFFGGAAB"[pitchClass]
    val sharp get() = pitchClass in setOf(1, 3, 6, 8, 10)
    val octave get() = midi / 12 - 1
    val inTune get() = abs(cents) <= 3.0
    val label get() = "$letter${if (sharp) "♯" else ""}$octave"
}

internal fun tune(frequency: Double, config: TunerConfig): TunedNote? {
    if (!frequency.isFinite() || frequency !in 28.0..1500.0) return null
    val midi = 69 + 12 * log2(frequency / config.concertA)
    val target = config.mode.target(midi)
    return TunedNote(target, (midi - target) * 100)
}

internal fun noteFrequency(midi: Int, concertA: Int = 440): Double =
    concertA * 2.0.pow((midi - 69) / 12.0)

/** YIN difference and cumulative mean normalization for monophonic PCM. Reuses its scratch buffers. */
internal class PitchDetector(private val sampleRate: Int = 16_000, windowSize: Int = 1_365) {
    private val minPeriod = (sampleRate / 1500).coerceAtLeast(2)
    private val maxPeriod = sampleRate / 28
    private val window = DoubleArray(windowSize)
    private val normalized = FloatArray(windowSize)
    private val difference = DoubleArray(maxPeriod + 1)
    private val comparisonSize = windowSize - maxPeriod

    init { require(comparisonSize >= maxPeriod) }

    fun estimate(pcm: ShortArray, stride: Int = 1): Double? {
        require(stride > 0 && pcm.size / stride >= window.size)
        var mean = 0.0
        for (i in window.indices) {
            var sum = 0
            for (j in 0 until stride) sum += pcm[i * stride + j]
            window[i] = sum.toDouble() / stride
            mean += window[i]
        }
        mean /= window.size
        // Keep the existing RMS 30 (~-60.8 dBFS) floor, already below -50 dBFS (~100), so soft notes still pass.
        if (window.sumOf { (it - mean) * (it - mean) } / window.size < MIN_RMS * MIN_RMS) return null

        var peak = 0f
        for (i in window.indices) {
            val centered = (window[i] - mean).toFloat()
            normalized[i] = centered
            val magnitude = abs(centered)
            if (magnitude > peak) peak = magnitude
        }
        if (peak > 0f) {
            for (i in normalized.indices) normalized[i] /= peak
        }

        var cumulative = 0.0
        for (period in 1..maxPeriod) {
            var sum = 0.0
            for (i in 0 until comparisonSize) {
                val delta = normalized[i].toDouble() - normalized[i + period].toDouble()
                sum += delta * delta
            }
            cumulative += sum
            difference[period] = if (cumulative > 0) sum * period / cumulative else 1.0
            val candidate = period - 1
            if (candidate >= minPeriod && difference[candidate] < YIN_THRESHOLD &&
                difference[candidate] < difference[candidate - 1] && difference[candidate] <= difference[period]
            ) {
                val left = difference[candidate - 1]
                val center = difference[candidate]
                val right = difference[period]
                val adjustment = (left - right) / (2 * (left + right - 2 * center))
                return sampleRate / (candidate + adjustment)
            }
        }
        return null
    }

    private companion object {
        const val MIN_RMS = 30.0
        const val YIN_THRESHOLD = 0.17
    }
}
