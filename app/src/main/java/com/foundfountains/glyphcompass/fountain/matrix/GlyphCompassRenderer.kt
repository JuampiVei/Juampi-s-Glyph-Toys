package com.foundfountains.glyphcompass.fountain.matrix

import android.graphics.Bitmap
import android.graphics.Color
import com.nothing.ketchum.Common
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

enum class CompassVisualState {
    SEARCHING,
    WAITING_FOR_GPS,   // acquiring a fresh, sufficiently accurate location
    FAR,              // > 100m
    APPROACHING,      // 30m - 100m
    PROXIMITY_PULSE,  // < 30m
    ARRIVED,          // < 10m
    OBSCURED          // in pocket
}

class GlyphCompassRenderer {

    companion object {
        const val MAX_BRIGHTNESS = 4095 // Nothing Phone (3) 12-bit LED PWM scale
    }

    val matrixLength: Int = try {
        val len = Common.getDeviceMatrixLength()
        if (len > 0) len else 25
    } catch (e: Throwable) {
        25
    }

    val totalLeds: Int = matrixLength * matrixLength
    private val center: Float = (matrixLength - 1) / 2.0f

    // Internal frame buffer of brightness values [0..255]
    private val frameBuffer = IntArray(totalLeds)

    /**
     * Determines current visual state based on distance and proximity sensor.
     * @param enableProximitySleep When false (default), device will NOT turn off upon proximity detection.
     */
    fun resolveVisualState(
        isObscured: Boolean,
        hasFountain: Boolean,
        distanceMeters: Double,
        enableProximitySleep: Boolean = false
    ): CompassVisualState {
        if (enableProximitySleep && isObscured) return CompassVisualState.OBSCURED
        if (!hasFountain) return CompassVisualState.SEARCHING

        return when {
            distanceMeters < 10.0 -> CompassVisualState.ARRIVED
            distanceMeters < 30.0 -> CompassVisualState.PROXIMITY_PULSE
            distanceMeters <= 100.0 -> CompassVisualState.APPROACHING
            else -> CompassVisualState.FAR
        }
    }

    /**
     * Renders a complete frame into an IntArray of size matrixLength * matrixLength.
     * Values are LED intensities [0..255].
     *
     * @param relativeAngle Angle in degrees towards fountain relative to phone head (0° = straight forward).
     * @param distanceMeters Distance in meters to the target fountain.
     * @param visualState Current visual state.
     * @param timestampMs Monotonic animation clock (e.g., System.currentTimeMillis()).
     */
    fun renderFrame(
        relativeAngle: Float,
        distanceMeters: Double,
        visualState: CompassVisualState,
        timestampMs: Long
    ): IntArray {
        // Clear frame buffer
        frameBuffer.fill(0)

        when (visualState) {
            CompassVisualState.OBSCURED -> {
                // All LEDs turned off to preserve battery
            }

            CompassVisualState.SEARCHING, CompassVisualState.WAITING_FOR_GPS -> {
                renderRadarSweep(timestampMs)
            }

            CompassVisualState.ARRIVED -> {
                renderWaterFountainRipples(timestampMs)
            }

            CompassVisualState.PROXIMITY_PULSE -> {
                val pulseProgress = (timestampMs % 750L) / 750.0f
                val pulseIntensity = (0.5f + 0.5f * sin(pulseProgress * 2.0 * PI)).toFloat()
                renderDirectionalArrow(relativeAngle, isPulsing = true, pulseIntensity = pulseIntensity)
            }

            CompassVisualState.APPROACHING, CompassVisualState.FAR -> {
                renderDirectionalArrow(relativeAngle, isPulsing = false, pulseIntensity = 0f)
            }
        }

        return frameBuffer.clone()
    }

    /**
     * Renders a sleek directional arrow pointing at relativeAngle on the 25x25 matrix.
     *
     * Angle convention:
     * 0°   -> UP    (dx = 0, dy = -1)
     * 90°  -> RIGHT (dx = 1, dy = 0)
     * 180° -> DOWN  (dx = 0, dy = 1)
     * 270° -> LEFT  (dx = -1, dy = 0)
     */
    private fun renderDirectionalArrow(angleDeg: Float, isPulsing: Boolean, pulseIntensity: Float) {
        // Convert to standard screen coordinate angle in radians
        // 0° points up: angleFromUp = angleDeg
        val rad = Math.toRadians((angleDeg - 90.0).toDouble())
        val dirX = cos(rad).toFloat()
        val dirY = sin(rad).toFloat()

        // Arrow dimensions
        val maxRadius = center - 1.5f
        val tipX = center + dirX * maxRadius
        val tipY = center + dirY * maxRadius

        val baseRadius = 2.0f
        val startX = center + dirX * baseRadius
        val startY = center + dirY * baseRadius

        // 1. Draw shaft from base to tip at maximum 12-bit hardware brightness
        drawAntiAliasedLine(startX, startY, tipX, tipY, MAX_BRIGHTNESS)

        // 2. Draw Chevron / Arrowhead at maximum 12-bit hardware brightness
        val headLength = 5.6f
        val wingAngleRad = Math.toRadians(35.0)

        // Left wing
        val leftRad = rad + PI - wingAngleRad
        val leftX = tipX + cos(leftRad).toFloat() * headLength
        val leftY = tipY + sin(leftRad).toFloat() * headLength
        drawAntiAliasedLine(tipX, tipY, leftX, leftY, MAX_BRIGHTNESS)

        // Right wing
        val rightRad = rad + PI + wingAngleRad
        val rightX = tipX + cos(rightRad).toFloat() * headLength
        val rightY = tipY + sin(rightRad).toFloat() * headLength
        drawAntiAliasedLine(tipX, tipY, rightX, rightY, MAX_BRIGHTNESS)

        // 3. Center Anchor & Pulse
        val coreBrightness = if (isPulsing) {
            (1800 + (2295 * pulseIntensity)).roundToInt().coerceIn(0, MAX_BRIGHTNESS)
        } else {
            MAX_BRIGHTNESS
        }

        drawFilledCircle(center, center, if (isPulsing) 2.5f else 1.8f, coreBrightness)

        // Rear tick mark (compass south indicator) at high brightness
        val tailX = center - dirX * 3.5f
        val tailY = center - dirY * 3.5f
        setPixelMax(tailX.roundToInt(), tailY.roundToInt(), 2500)
    }

    /**
     * Renders expanding water ripples ("gota de agua / fuente").
     * Simulates concentric water waves expanding from center outward.
     */
    private fun renderWaterFountainRipples(timestampMs: Long) {
        val maxR = center + 1.0f
        val period = 1400.0 // ms per ripple cycle
        val phase = (timestampMs % period.toLong()) / period

        // Two concentric expanding rings
        val r1 = (phase * maxR).toFloat()
        val r2 = (((phase + 0.5) % 1.0) * maxR).toFloat()

        for (y in 0 until matrixLength) {
            for (x in 0 until matrixLength) {
                val d = hypot(x - center, y - center)

                // Ring 1 intensity
                val diff1 = abs(d - r1)
                val ring1 = if (diff1 < 1.6f) {
                    val fade = (1.0f - (r1 / maxR)).coerceIn(0f, 1f)
                    ((1.0f - (diff1 / 1.6f)) * MAX_BRIGHTNESS * fade).toInt()
                } else 0

                // Ring 2 intensity
                val diff2 = abs(d - r2)
                val ring2 = if (diff2 < 1.6f) {
                    val fade = (1.0f - (r2 / maxR)).coerceIn(0f, 1f)
                    ((1.0f - (diff2 / 1.6f)) * MAX_BRIGHTNESS * fade).toInt()
                } else 0

                // Center fountain fountainhead drop pulse
                val centerDrop = if (d < 1.8f) {
                    (3000 + (1095 * sin(phase * 4.0 * PI))).toInt().coerceIn(0, MAX_BRIGHTNESS)
                } else 0

                val combined = (ring1 + ring2 + centerDrop).coerceIn(0, MAX_BRIGHTNESS)
                if (combined > 0) {
                    setPixelMax(x, y, combined)
                }
            }
        }
    }

    /**
     * Renders a bright rotating radar beam and glowing compass rose when searching or starting up.
     */
    private fun renderRadarSweep(timestampMs: Long) {
        val period = 1400.0 // ms per full 360° rotation (faster, more dynamic)
        val sweepAngle = ((timestampMs % period.toLong()) / period * 360.0).toFloat()
        val sweepRad = Math.toRadians((sweepAngle - 90.0).toDouble())

        val beamDirX = cos(sweepRad).toFloat()
        val beamDirY = sin(sweepRad).toFloat()
        val maxR = center - 1.0f

        // 1. Cardinal Tick Marks (N, S, E, W) - Always bright so the matrix is never dark
        val cInt = center.roundToInt()
        // North indicator (double bright tick)
        setPixelMax(cInt, 0, MAX_BRIGHTNESS)
        setPixelMax(cInt, 1, MAX_BRIGHTNESS)
        setPixelMax(cInt - 1, 0, (MAX_BRIGHTNESS * 0.7f).toInt())
        setPixelMax(cInt + 1, 0, (MAX_BRIGHTNESS * 0.7f).toInt())

        // South, East, West ticks
        setPixelMax(cInt, matrixLength - 1, (MAX_BRIGHTNESS * 0.5f).toInt())
        setPixelMax(matrixLength - 1, cInt, (MAX_BRIGHTNESS * 0.5f).toInt())
        setPixelMax(0, cInt, (MAX_BRIGHTNESS * 0.5f).toInt())

        // 2. High-contrast perimeter ring
        for (y in 0 until matrixLength) {
            for (x in 0 until matrixLength) {
                val d = hypot(x - center, y - center)
                if (abs(d - maxR) < 0.7f) {
                    setPixelMax(x, y, 1600)
                }
            }
        }

        // 3. Draw rotating sweep line at full MAX_BRIGHTNESS
        drawAntiAliasedLine(center, center, center + beamDirX * maxR, center + beamDirY * maxR, MAX_BRIGHTNESS)

        // 4. Draw phosphor wake behind beam
        for (i in 1..5) {
            val tailAngle = sweepAngle - (i * 10.0f)
            val tailRad = Math.toRadians((tailAngle - 90.0).toDouble())
            val intensity = ((MAX_BRIGHTNESS * 0.85f) / i).toInt()
            val tx = center + cos(tailRad).toFloat() * maxR * 0.9f
            val ty = center + sin(tailRad).toFloat() * maxR * 0.9f
            drawAntiAliasedLine(center, center, tx, ty, intensity)
        }

        // 5. Pulsing solid center compass hub
        val pulse = (2800 + 1295 * sin((timestampMs % 800L) / 800.0 * 2.0 * PI)).toInt().coerceIn(0, MAX_BRIGHTNESS)
        drawFilledCircle(center, center, 2.0f, pulse)
    }

    /**
     * Anti-aliased line drawing using Xiaolin Wu's algorithm / subpixel projection.
     */
    private fun drawAntiAliasedLine(x0: Float, y0: Float, x1: Float, y1: Float, maxBrightness: Int) {
        val dx = x1 - x0
        val dy = y1 - y0
        val dist = hypot(dx, dy)
        if (dist < 0.001f) {
            setPixelBlend(x0.roundToInt(), y0.roundToInt(), maxBrightness)
            return
        }

        val steps = (dist * 2.5f).toInt().coerceAtLeast(2)
        val stepX = dx / steps
        val stepY = dy / steps

        var currX = x0
        var currY = y0

        for (i in 0..steps) {
            val ix = currX.toInt()
            val iy = currY.toInt()

            val fx = currX - ix
            val fy = currY - iy

            // Solid maximum brightness on core path with anti-aliasing wings
            setPixelMax(ix, iy, maxBrightness)
            val bX = (maxBrightness * fx * 1.2f).toInt().coerceIn(0, MAX_BRIGHTNESS)
            val bY = (maxBrightness * fy * 1.2f).toInt().coerceIn(0, MAX_BRIGHTNESS)
            if (bX > 400) setPixelMax(ix + 1, iy, bX)
            if (bY > 400) setPixelMax(ix, iy + 1, bY)

            currX += stepX
            currY += stepY
        }
    }

    private fun drawFilledCircle(cx: Float, cy: Float, radius: Float, brightness: Int) {
        val minX = (cx - radius - 1).toInt().coerceAtLeast(0)
        val maxX = (cx + radius + 1).toInt().coerceAtMost(matrixLength - 1)
        val minY = (cy - radius - 1).toInt().coerceAtLeast(0)
        val maxY = (cy + radius + 1).toInt().coerceAtMost(matrixLength - 1)

        for (y in minY..maxY) {
            for (x in minX..maxX) {
                val d = hypot(x - cx, y - cy)
                if (d <= radius) {
                    val falloff = (1.0f - (d / radius) * 0.3f).coerceIn(0f, 1f)
                    setPixelMax(x, y, (brightness * falloff).toInt())
                }
            }
        }
    }

    private fun setPixelBlend(x: Int, y: Int, value: Int) {
        if (x in 0 until matrixLength && y in 0 until matrixLength) {
            val idx = y * matrixLength + x
            frameBuffer[idx] = (frameBuffer[idx] + value).coerceIn(0, MAX_BRIGHTNESS)
        }
    }

    private fun setPixelMax(x: Int, y: Int, value: Int) {
        if (x in 0 until matrixLength && y in 0 until matrixLength) {
            val idx = y * matrixLength + x
            if (value > frameBuffer[idx]) {
                frameBuffer[idx] = value.coerceIn(0, MAX_BRIGHTNESS)
            }
        }
    }

    /**
     * Converts a raw frame buffer into an ARGB Bitmap for UI rendering.
     */
    fun createPreviewBitmap(buffer: IntArray): Bitmap {
        val bitmap = Bitmap.createBitmap(matrixLength, matrixLength, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(totalLeds)
        for (i in 0 until totalLeds) {
            val b = ((buffer[i].coerceIn(0, MAX_BRIGHTNESS) * 255) / MAX_BRIGHTNESS)
            pixels[i] = Color.argb(255, b, b, b)
        }
        bitmap.setPixels(pixels, 0, matrixLength, 0, 0, matrixLength, matrixLength)
        return bitmap
    }
}
