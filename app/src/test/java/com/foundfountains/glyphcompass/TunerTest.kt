package com.foundfountains.glyphcompass

import com.foundfountains.glyphcompass.pitwall.PitPanelGeometry
import com.foundfountains.glyphcompass.tuner.*
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class TunerTest {
    @Test fun detectsLowBassAndHigherNotesWithHarmonics() {
        val detector = PitchDetector()
        for (frequency in listOf(41.20, 82.41, 196.0, 440.0, 659.25, 1100.0)) {
            val pcm = ShortArray(4095) { i ->
                val phase = 2 * PI * i * frequency / 48000
                (2200 * sin(phase) + 4800 * sin(2 * phase) + 1800 * sin(3 * phase)).toInt().toShort()
            }
            val note = tune(requireNotNull(detector.estimate(pcm, stride = 3)), TunerConfig())!!
            val expected = tune(frequency, TunerConfig())!!
            assertEquals(expected.midi, note.midi)
            assertEquals(expected.cents, note.cents, 5.0)
        }
    }

    @Test fun ignoresSilenceConstantOffsetAndNoise() {
        val detector = PitchDetector()
        val random = Random(19)
        assertNull(detector.estimate(ShortArray(1365)))
        assertNull(detector.estimate(ShortArray(1365) { 2000 }))
        assertNull(detector.estimate(ShortArray(1365) { random.nextInt(-5000, 5000).toShort() }))
    }

    @Test fun detectsQuietNotesWithoutAcceptingLowLevelNoise() {
        val detector = PitchDetector()
        val quietNote = ShortArray(4095) { i -> (58 * sin(2 * PI * i * 110.0 / 48_000)).toInt().toShort() }
        assertEquals(110.0, requireNotNull(detector.estimate(quietNote, stride = 3)), 0.4)
        val random = Random(48)
        val quietNoise = ShortArray(1365) { random.nextInt(-80, 81).toShort() }
        assertNull(detector.estimate(quietNoise))
        assertNull(detector.estimate(ShortArray(1365) { if (it % 2 == 0) 2 else -2 }))
    }

    @Test fun detectsVeryQuietA4SineWave() {
        val detector = PitchDetector()
        val quietA4 = ShortArray(1365) { i -> (260 * sin(2 * PI * i * 440.0 / 16_000)).toInt().toShort() }
        val frequency = requireNotNull(detector.estimate(quietA4))
        assertEquals(440.0, frequency, 1.0)
        assertEquals("A4", tune(frequency, TunerConfig())!!.label)
    }

    @Test fun discardsNearZeroNoiseAndSilence() {
        val detector = PitchDetector()
        val random = Random(73)
        val nearZeroNoise = ShortArray(1365) { random.nextInt(-15, 16).toShort() }
        val nearZeroSine = ShortArray(1365) { i -> (15 * sin(2 * PI * i * 440.0 / 16_000)).toInt().toShort() }
        assertNull(detector.estimate(nearZeroNoise))
        assertNull(detector.estimate(nearZeroSine))
    }

    @Test fun concertReferenceAdjustsCentsAndInstrumentModesChooseOpenStrings() {
        assertEquals("A4", tune(442.0, TunerConfig(concertA = 442))!!.label)
        assertEquals(0.0, tune(442.0, TunerConfig(concertA = 442))!!.cents, 0.001)
        assertEquals(7.85, tune(442.0, TunerConfig())!!.cents, 0.01)
        val nearLowE = noteFrequency(41)
        assertEquals("F2", tune(nearLowE, TunerConfig())!!.label)
        assertEquals("E2", tune(nearLowE, TunerConfig(TuningMode.GUITAR))!!.label)
        assertEquals("E1", tune(noteFrequency(28), TunerConfig(TuningMode.BASS))!!.label)
        assertEquals("G4", tune(noteFrequency(67), TunerConfig(TuningMode.UKULELE))!!.label)
        assertEquals("E5", tune(noteFrequency(76), TunerConfig(TuningMode.VIOLIN))!!.label)
        assertEquals("C♯4", tune(noteFrequency(61), TunerConfig())!!.label)
    }

    @Test fun matrixSharpHasTwoSeparateStemsAndTwoCrossbars() {
        val panel = PitPanelGeometry.PHONE_3
        val frame = TunerMatrix.render(TunedNote(70, 0.0), panel)
        // The note row reads A♯, not B♭. The accidental starts at x=11 and uses 2x2 pixels per dot.
        val accidental = (0..4).map { row ->
            (0..4).joinToString("") { col ->
                if (frame[(7 + 2 * row) * panel.length + 11 + 2 * col] == 1200) "#" else "."
            }
        }
        assertEquals(listOf(".#.#.", "#####", ".#.#.", "#####", ".#.#."), accidental)
        assertEquals("A♯4", TunedNote(70, 0.0).label)
        assertEquals("B4", TunedNote(71, 0.0).label)
    }

    @Test fun matrixMovesLeftAndRightAndRespectsSafeArea() {
        for (panel in PitPanelGeometry.entries) {
            val size = panel.length
            val meterY = if (size == 25) 18 else 9
            val center = size / 2
            fun marker(cents: Double): Int {
                val frame = TunerMatrix.render(TunedNote(61, cents), panel)
                assertEquals(size * size, frame.size)
                frame.forEachIndexed { i, brightness ->
                    if (brightness != 0) assertTrue(panel.contains(i % size, i / size))
                }
                val markers = (0 until size).filter { frame[(meterY + 1) * size + it] == 1200 }
                assertEquals(if (TunedNote(61, cents).inTune) 3 else 1, markers.size)
                return markers[markers.size / 2]
            }
            assertTrue(marker(-30.0) < center)
            assertEquals(center, marker(2.5))
            assertTrue(marker(30.0) > center)
            val waiting = TunerMatrix.render(null, panel)
            assertTrue(waiting.any { it > 0 })
            assertTrue(waiting.drop((meterY - 1) * size).all { it == 0 })
        }
    }

    @Test fun modeCycleWrapsAndEachBadgeHasItsOwnFrame() {
        val panel = PitPanelGeometry.PHONE_3
        val badges = listOf("CH", "GT", "BS", "UK", "VI")
        var mode = TuningMode.CHROMATIC
        val frames = badges.map { badge ->
            assertEquals(badge, mode.badge)
            TunerMatrix.render(null, panel, mode).toList().also { mode = mode.next() }
        }
        assertEquals(TuningMode.CHROMATIC, mode)
        assertEquals(badges.size, frames.distinct().size)
    }

    @Test fun vibrationRequiresStablePitchAndDoesNotRepeatUntilRearmed() {
        val feedback = TunerFeedback()
        val note = TunedNote(69, 2.0)
        for (time in 0L..300L step 100L) assertFalse(feedback.update(note, time))
        assertTrue(feedback.update(note, 400))
        for (time in 500L..1500L step 100L) assertFalse(feedback.update(note, time))
        assertFalse(feedback.update(TunedNote(69, 4.0), 1600)) // In the hysteresis band.
        assertFalse(feedback.update(note, 1700))
        assertFalse(feedback.update(TunedNote(69, 7.0), 1800))
        for (time in 1900L..2200L step 100L) assertFalse(feedback.update(note, time))
        assertTrue(feedback.update(note, 2300))
        assertFalse(feedback.update(note, 3500)) // A gap is not a continuous stable reading.
    }
}
