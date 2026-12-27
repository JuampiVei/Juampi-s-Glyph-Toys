package com.foundfountains.glyphcompass.pitwall

import java.time.Instant
import java.util.Locale
import kotlin.math.ceil

/** Conservative usable cells transcribed from the opaque white LEDs in Nothing's allocation SVG.
 * Dim background cells and yellow reference cells are deliberately excluded. */
internal enum class PitPanelGeometry(val length: Int, private val rowInsets: List<Int>) {
    PHONE_3(25, listOf(9, 7, 5, 4, 3, 2, 2, 1, 1, 0, 0, 0, 0, 0, 0, 0, 1, 1, 2, 2, 3, 4, 5, 7, 9)),
    PHONE_4A_PRO(13, listOf(4, 2, 1, 1, 0, 0, 0, 0, 0, 1, 1, 2, 4));

    fun contains(x: Int, y: Int): Boolean {
        val inset = rowInsets.getOrNull(y) ?: return false
        if (x !in inset until length - inset) return false
        return !(y == length / 2 && x == length - 1 || y == length - 1 && x == length / 2)
    }

    companion object {
        fun forLength(length: Int): PitPanelGeometry? = entries.firstOrNull { it.length == length }
    }
}

/** Native frames for the simplified favorite display; legacy replay uses a separate logical grid. */
internal object PitMatrix {
    const val SIZE = 15
    const val BRIGHTNESS = 1200
    private val font = mapOf(
        '0' to "75557", '1' to "26227", '2' to "71747", '3' to "71717", '4' to "55711",
        '5' to "74717", '6' to "74757", '7' to "71111", '8' to "75757", '9' to "75717",
        'A' to "25755", 'B' to "65656", 'C' to "74447", 'D' to "65556", 'E' to "74647",
        'F' to "74644", 'G' to "74557", 'H' to "55755", 'I' to "72227", 'J' to "11157",
        'K' to "55655", 'L' to "44447", 'M' to "57555", 'N' to "77555", 'O' to "75557",
        'P' to "75744", 'Q' to "75573", 'R' to "75655", 'S' to "74717", 'T' to "72222",
        'U' to "55557", 'V' to "55552", 'W' to "55575", 'X' to "55255", 'Y' to "55222",
        'Z' to "71247", '-' to "00700", '/' to "11244", '?' to "71202", ' ' to "00000"
    )

    private fun text(frame: IntArray, text: String, y: Int, tall: Boolean = false, compact: Boolean = false) {
        val spacing = if (compact) 3 else 4
        val height = if (tall) 2 else 1
        val label = text.take(if (compact) 5 else 4)
        val x = (SIZE - (spacing * label.length + 3 - spacing)) / 2
        label.forEachIndexed { i, c ->
            (font[c] ?: font.getValue('?')).forEachIndexed { row, mask ->
                for (col in 0..2) if (mask.digitToInt() and (4 shr col) != 0) {
                    repeat(height) { dy -> frame[(y + row * height + dy) * SIZE + x + i * spacing + col] = BRIGHTNESS }
                }
            }
        }
    }

    private val badgePattern = Regex("[A-Z0-9]{1,3}")
    private val compactPracticeFont = mapOf(
        'F' to "764", 'P' to "774",
        '0' to "757", '1' to "262", '2' to "367", '3' to "727", '4' to "571",
        '5' to "637", '6' to "457", '7' to "711", '8' to "575", '9' to "753", '-' to "070"
    )
    // The first row of the small panel's tag has one fewer LED at each end.
    private val compactPracticeTagFont = compactPracticeFont + mapOf('F' to "364", '2' to "267", '3' to "627")
    private val compactBadgeFont = font.mapValues { (_, rows) ->
        // Omit a repeated middle row (or the penultimate row) to fit the badge above the tapered edge.
        val row = (1..3).firstOrNull { rows[it] == rows[it + 1] } ?: 3
        rows.removeRange(row, row + 1)
    }

    fun render(display: PitDisplay, geometry: PitPanelGeometry, liveDotOn: Boolean = true): IntArray {
        val size = geometry.length
        val frame = IntArray(size * size)
        val large = geometry == PitPanelGeometry.PHONE_3
        fun pixel(x: Int, y: Int) {
            check(geometry.contains(x, y)) { "Pit pixel ($x, $y) is outside the ${size}×$size safe area" }
            frame[y * size + x] = BRIGHTNESS
        }
        fun line(label: String, y: Int, scale: Int = 1, alphabet: Map<Char, String> = font) {
            val glyphWidth = 3 * scale
            val stride = glyphWidth + 1
            val x = (size - (label.length * stride - 1)) / 2
            label.forEachIndexed { i, c ->
                alphabet.getValue(c).forEachIndexed { row, mask ->
                    for (col in 0..2) if (mask.digitToInt() and (4 shr col) != 0) {
                        repeat(scale) { dy -> repeat(scale) { dx ->
                            pixel(x + i * stride + col * scale + dx, y + row * scale + dy)
                        } }
                    }
                }
            }
        }
        val position = display.position?.takeIf { it in 1..99 }
        val rank = position?.let { if (large) "P$it" else "$it" } ?: "--"
        val badge = display.label?.uppercase(Locale.ROOT)?.takeIf(badgePattern::matches)
            ?: if (display.favoriteId != null) "---" else null
        val practiceTag = when (val kind = display.sessionKind) {
            RaceKind.FP1, RaceKind.FP2, RaceKind.FP3 -> kind.glyph
            else -> null
        }
        val alertTag = when (display.alert) {
            Critical.RED -> "RF"
            Critical.SC -> "SC"
            Critical.VSC -> "VSC"
            Critical.YELLOW -> "YF"
            null -> null
        }
        if (alertTag != null) {
            if (large) {
                line(alertTag, 3, 1)
                line(rank, 10, 1)
                badge?.let { line(it, 16, 1) }
            } else {
                line(alertTag, 2, 1)
                line(rank, 7, 1)
            }
        } else if (practiceTag != null) {
            if (large) {
                line(practiceTag, 2)
                line(rank, 8, 2)
                badge?.let { line(it, 18) }
            } else {
                line(practiceTag, 1, alphabet = compactPracticeTagFont)
                line(rank, 4, alphabet = compactPracticeFont)
                badge?.let { line(it, 7, alphabet = compactBadgeFont) }
            }
        } else {
            line(rank, if (large) 5 else 1, if (large) 2 else 1)
            badge?.let { line(it, if (large) 16 else 6) }
        }
        if (display.live && liveDotOn) {
            val x = if (large) 19 else 11
            val y = when {
                alertTag != null || practiceTag == null -> if (large) 17 else 3
                large -> 18
                else -> 5
            }
            for (dy in 0..1) repeat(if (large) 2 else 1) { dx -> pixel(x + dx, y + dy) }
        }
        return frame
    }

    fun countdown(next: NextSession, now: Instant): Pair<String, Long> {
        val ms = (next.startsAt.toEpochMilli() - now.toEpochMilli()).coerceAtLeast(0)
        val (unit, suffix) = when {
            ms > 86_400_000 -> 86_400_000L to "D"
            ms > 3_600_000 -> 3_600_000L to "H"
            else -> 60_000L to "M"
        }
        val value = ceil(ms.toDouble() / unit).toLong()
        return "$value$suffix" to (ms - (value - 1) * unit).coerceAtLeast(1)
    }

    fun render(view: View, now: Instant, warningOn: Boolean = true): IntArray = IntArray(SIZE * SIZE).also { f ->
        when (view) {
            is View.Replay -> {
                val content = render(view.frame, now, warningOn)
                // Persistent rewind chevrons, including during the dark phase of a warning.
                for (y in 0 until 12) for (x in 0 until SIZE) {
                    f[y * SIZE + x] = content[(y * SIZE / 12) * SIZE + x]
                }
                listOf("..#..#", ".#..#.", "..#..#").forEachIndexed { y, row ->
                    row.forEachIndexed { x, pixel -> if (pixel == '#') f[(12 + y) * SIZE + 4 + x] = BRIGHTNESS }
                }
            }
            View.Waiting -> text(f, "WAIT", 5)
            View.Stale -> text(f, "OLD", 5)
            View.NoDriver -> text(f, "---", 5)
            is View.Position -> text(f, view.position?.let { if (it < 10) "P$it" else "$it" } ?: "--", 2, tall = true)
            is View.Identifier -> text(f, view.label, 2, tall = true)
            is View.Full -> {
                val pos = view.position?.toString() ?: "-"
                // Fit two-digit positions plus official three-letter name without merging glyph strokes.
                if (pos.length + view.label.length > 4) {
                    text(f, pos, 0)
                    text(f, view.label, 5)
                } else text(f, pos + view.label, 1)
                val line = when (val progress = view.progress) {
                    is Progress.Laps -> progress.current?.let { lap -> progress.total?.let { "$lap/$it" } ?: "L$lap" }
                    is Progress.SessionClock -> progress.remainingSeconds?.let { "${(it + 59) / 60}M" }
                    null -> null
                }
                line?.let { text(f, it, 10, compact = it.length > 4) }
            }
            is View.Warning -> if (warningOn) {
                text(f, view.kind.name, 1)
                val icon = if (view.kind == Critical.RED) listOf("#######", "#....#.", "#####..", "#......", "#......")
                    else listOf("..#####..", ".#.....#.", "#########", "##.###.##", ".##...##.")
                icon.forEachIndexed { y, line -> line.forEachIndexed { x, pixel ->
                    if (pixel == '#') f[(8 + y) * SIZE + (SIZE - line.length) / 2 + x] = BRIGHTNESS
                } }
            }
            is View.Podium -> if (view.labels.isEmpty()) text(f, "---", 5) else
                view.labels.take(3).forEachIndexed { i, label -> text(f, "${i + 1}$label", i * 5) }
            is View.Countdown -> if (view.next == null) text(f, "---", 5) else {
                text(f, view.next.label, 1)
                text(f, countdown(view.next, now).first, 9)
            }
        }
    }

    fun scale(frame: IntArray, size: Int): IntArray {
        require(frame.size == SIZE * SIZE && size > 0)
        return IntArray(size * size) { i ->
            val x = i % size
            val y = i / size
            frame[((2 * y + 1) * SIZE / (2 * size)) * SIZE + (2 * x + 1) * SIZE / (2 * size)]
        }
    }
}

/** Preview-only source. Never read by a Toy, cache or provider. */
internal object PitDemo {
    val drivers = listOf(Driver("demo-a", "ALO", 14, 4), Driver("demo-b", "NOR", 4, 1),
        Driver("demo-c", "LEC", 16, 2), Driver("demo-d", "RUS", 63, 3))
    val session = Session.Live("preview", true, drivers, Progress.Laps(42, 58), emptyList())
}
