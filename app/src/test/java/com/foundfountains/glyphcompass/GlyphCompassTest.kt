package com.foundfountains.glyphcompass

import com.foundfountains.glyphcompass.fountain.matrix.CompassVisualState
import com.foundfountains.glyphcompass.fountain.matrix.GlyphCompassRenderer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GlyphCompassTest {

    @Test
    fun testRelativeAngleCalculation() {
        // Case 1: Phone points North (0°), fountain is North (0°) -> relative 0°
        val phoneAzimuth1 = 0f
        val fountainBearing1 = 0f
        val rel1 = (fountainBearing1 - phoneAzimuth1 + 360f) % 360f
        assertEquals(0f, rel1, 0.001f)

        // Case 2: Phone points North (0°), fountain is East (90°) -> relative 90° (Right)
        val phoneAzimuth2 = 0f
        val fountainBearing2 = 90f
        val rel2 = (fountainBearing2 - phoneAzimuth2 + 360f) % 360f
        assertEquals(90f, rel2, 0.001f)

        // Case 3: Phone points East (90°), fountain is North (0°) -> relative 270° (Left)
        val phoneAzimuth3 = 90f
        val fountainBearing3 = 0f
        val rel3 = (fountainBearing3 - phoneAzimuth3 + 360f) % 360f
        assertEquals(270f, rel3, 0.001f)

        // Case 4: Phone points NW (315°), fountain is NE (45°) -> relative 90°
        val phoneAzimuth4 = 315f
        val fountainBearing4 = 45f
        val rel4 = (fountainBearing4 - phoneAzimuth4 + 360f) % 360f
        assertEquals(90f, rel4, 0.001f)
    }

    @Test
    fun testRendererOutputSizeAndBounds() {
        val renderer = GlyphCompassRenderer()
        assertEquals(25, renderer.matrixLength)
        assertEquals(625, renderer.totalLeds)

        val frame = renderer.renderFrame(
            relativeAngle = 45f,
            distanceMeters = 150.0,
            visualState = CompassVisualState.FAR,
            timestampMs = 1000L
        )

        assertEquals(625, frame.size)
        // Verify all values are within [0..4095]
        for (v in frame) {
            assertTrue("Value $v must be between 0 and 4095", v in 0..4095)
        }
    }

    @Test
    fun testVisualStateTransitions() {
        val renderer = GlyphCompassRenderer()

        // Obscured in pocket (when proximity sleep is enabled)
        assertEquals(
            CompassVisualState.OBSCURED,
            renderer.resolveVisualState(
                isObscured = true,
                hasFountain = true,
                distanceMeters = 50.0,
                enableProximitySleep = true
            )
        )

        // Obscured ignored by default
        assertEquals(
            CompassVisualState.APPROACHING,
            renderer.resolveVisualState(
                isObscured = true,
                hasFountain = true,
                distanceMeters = 50.0,
                enableProximitySleep = false
            )
        )

        // No fountain found / searching
        assertEquals(
            CompassVisualState.SEARCHING,
            renderer.resolveVisualState(isObscured = false, hasFountain = false, distanceMeters = 0.0)
        )

        // Arrived (< 10m)
        assertEquals(
            CompassVisualState.ARRIVED,
            renderer.resolveVisualState(isObscured = false, hasFountain = true, distanceMeters = 8.5)
        )

        // Proximity pulse (< 30m)
        assertEquals(
            CompassVisualState.PROXIMITY_PULSE,
            renderer.resolveVisualState(isObscured = false, hasFountain = true, distanceMeters = 22.0)
        )

        // Approaching (30m - 100m)
        assertEquals(
            CompassVisualState.APPROACHING,
            renderer.resolveVisualState(isObscured = false, hasFountain = true, distanceMeters = 75.0)
        )

        // Far (> 100m)
        assertEquals(
            CompassVisualState.FAR,
            renderer.resolveVisualState(isObscured = false, hasFountain = true, distanceMeters = 450.0)
        )
    }
}
