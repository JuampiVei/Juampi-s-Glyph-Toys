package com.foundfountains.glyphcompass.fountain.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

class GlyphMatrixPreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val matrixLength = 25
    private var frameData: IntArray? = null

    private val ledPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#2A2A32")
        strokeWidth = 3f
    }

    fun updateFrame(data: IntArray?) {
        frameData = data
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val w = width.toFloat()
        val h = height.toFloat()
        val size = minOf(w, h)

        val padding = 12f
        val usableSize = size - (padding * 2)
        val cellSize = usableSize / matrixLength
        val ledRadius = cellSize * 0.38f

        val startX = (w - usableSize) / 2.0f
        val startY = (h - usableSize) / 2.0f

        // Draw matrix chassis / border (Nothing aesthetic rounded rect)
        canvas.drawRoundRect(
            startX - 8f, startY - 8f,
            startX + usableSize + 8f, startY + usableSize + 8f,
            24f, 24f, borderPaint
        )

        val data = frameData

        for (row in 0 until matrixLength) {
            for (col in 0 until matrixLength) {
                val cx = startX + (col + 0.5f) * cellSize
                val cy = startY + (row + 0.5f) * cellSize

                val idx = row * matrixLength + col
                val rawVal = if (data != null && idx < data.size) data[idx].coerceIn(0, 4095) else 0
                val brightness = (rawVal * 255) / 4095

                if (brightness > 10) {
                    // LED ON: white with intensity and alpha
                    val alpha = brightness
                    ledPaint.color = Color.argb(alpha, 255, 255, 255)
                    // Glow ring
                    if (brightness > 150) {
                        ledPaint.color = Color.argb(40, 255, 255, 255)
                        canvas.drawCircle(cx, cy, ledRadius * 1.35f, ledPaint)
                    }
                    ledPaint.color = Color.argb(alpha, 255, 255, 255)
                    canvas.drawCircle(cx, cy, ledRadius, ledPaint)
                } else {
                    // LED OFF: faint grey indicator
                    ledPaint.color = Color.parseColor("#18181D")
                    canvas.drawCircle(cx, cy, ledRadius * 0.75f, ledPaint)
                }
            }
        }
    }
}
