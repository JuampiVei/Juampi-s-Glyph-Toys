package com.foundfountains.glyphcompass.tuner

import com.foundfountains.glyphcompass.pitwall.PitPanelGeometry
import kotlin.math.abs
import kotlin.math.roundToInt

internal object TunerMatrix {
    private val letters = mapOf(
        'A' to "25755", 'B' to "65656", 'C' to "74447", 'D' to "65556",
        'E' to "74647", 'F' to "74644", 'G' to "74557", 'H' to "55755",
        'I' to "72227", 'K' to "55655", 'S' to "74717", 'T' to "72222",
        'U' to "55557", 'V' to "55552", '-' to "00700"
    )

    fun render(note: TunedNote?, panel: PitPanelGeometry, mode: TuningMode = TuningMode.CHROMATIC): IntArray {
        val size = panel.length
        val frame = IntArray(size * size)
        fun pixel(x: Int, y: Int, brightness: Int) {
            if (panel.contains(x, y)) frame[y * size + x] = brightness
        }
        val large = size == 25
        val scale = if (large) 2 else 1
        val mid = size / 2
        fun text(label: String, top: Int, zoom: Int, intensity: Int) {
            // Give the sharp five columns so both vertical strokes stay visible.
            val width = (label.length * 4 - 1 + 2 * label.count { it == '♯' }) * zoom
            var left = (size - width) / 2
            label.forEach { char ->
                val sharp = char == '♯'
                val columns = if (sharp) 5 else 3
                val rows = if (sharp) intArrayOf(10, 31, 10, 31, 10)
                    else letters.getValue(char).map { it.digitToInt() }.toIntArray()
                rows.forEachIndexed { row, mask ->
                    for (col in 0 until columns) if (mask and (1 shl (columns - 1 - col)) != 0) {
                        repeat(zoom) { dy -> repeat(zoom) { dx ->
                            pixel(left + col * zoom + dx, top + row * zoom + dy, intensity)
                        } }
                    }
                }
                left += (columns + 1) * zoom
            }
        }
        if (large) text(mode.badge, 1, 1, 650)
        val label = when {
            note == null && !large -> mode.badge
            note == null -> "-"
            note.sharp -> "${note.letter}♯"
            else -> "${note.letter}"
        }
        text(label, if (large) 7 else 2, scale, 1200)
        if (note != null) {
            val meterY = if (large) 18 else 9
            val reach = if (large) 9 else 4
            for (x in mid - reach..mid + reach) pixel(x, meterY,
                when (x) { mid -> 420; mid - reach, mid + reach -> 280; else -> 140 })
            val distance = if (note.inTune) 0 else
                (abs(note.cents).coerceAtMost(50.0) * reach / 50).roundToInt().coerceAtLeast(1)
            val cursor = mid + if (note.cents < 0) -distance else distance
            for (y in meterY - 1..meterY + 1) pixel(cursor, y, 1200)
            if (note.inTune) {
                // A solid target is visually distinct from the moving needle.
                for (x in mid - 1..mid + 1) for (y in meterY - 1..meterY + 1) pixel(x, y, 1200)
            }
        }
        return frame
    }
}
