package app.orchard.tv.settings

/**
 * Shared Home geometry; copied into native Lite without UI or platform dependencies.
 *
 * 对标 HaloTV 6.0 `settings/DockSize.kt`。当前 fork 桌面仍走横幅(shape 0)，本对象先把
 * 三形状(0 横幅 / 1 圆角方形 squircle / 2 圆形)的几何与圆角公式作为地基落地；
 * 现有 HomeScreen 布局暂未切换形状，方形/圆形接入在下一刀接 GridMetrics 时启用。
 */
object DockSize {
    val HOME_COLUMNS = 4..10
    private val banners = 4..8
    fun columns(shape: Int) = if (normalizeShape(shape) == 0) banners else HOME_COLUMNS

    fun horizontal(index: Int, size: Int, columns: Int, direction: Int): Int {
        if (index !in 0 until size || columns < 1) return index
        val first = index - index % columns
        val occupied = minOf(columns, size - first)
        return first + (index - first + occupied + direction) % occupied
    }

    // Keep rectangular tiles on the full grid. A short compact Dock row is centred
    // as a group, while every grid row, including the final partial one, starts at the rail.
    fun dockShift(index: Int, count: Int, cols: Int, shape: Int, width: Float, gap: Float, screen: Float): Float {
        if (shape == 0) return 0f
        val col = index % cols
        val used = (count - index + col).coerceIn(1, cols)
        val space = minOf(gap, 42f)
        return (screen - used * width - (used - 1) * space) / 2 - TILE_INSET + col * (space - gap)
    }
    const val DEFAULT = 1
    const val FOCUS_SCALE = 1.20f
    // Labels sit over the existing Dock. A thin extra wash keeps its hue and
    // texture visible. With no backplate use the clear finish on the shelf.
    fun captionFill(style: Int) = if (style == 0) 0x690B1629 else 0x570B1629
    fun captionRim(style: Int) = if (style == 0) 0x31FFFFFF else 0x44FFFFFF

    // Glyph ink has a different centre from the font line, especially with
    // Chinese fallback fonts. If an odd pixel remains, leave it below the text.
    fun captionBaseline(height: Int, top: Int, bottom: Int, fallback: Int): Int =
        if (bottom <= top || bottom - top > height) fallback else (height - top - bottom) / 2

    // Use the plate finish even with a sliding ring or a video without a poster.
    fun glassWash(style: Int, darkInk: Boolean, sampled: Boolean): Int {
        val alpha = when (style) {
            1 -> if (sampled) 68 else 104
            0 -> if (sampled) 92 else 173
            else -> 158
        }
        return (alpha shl 24) or if (darkInk) 0xF8FAFF else 0x0B1425
    }
    fun glassRim(style: Int) = if (style == 1) 0x58FFFFFF else 0x32FFFFFF
    const val GRID_SCALE = 1.09f

    // First travel covers almost the whole screen. Start immediately without a jump,
    // then settle with zero terminal velocity. Native and Compose use the same clock.
    fun cross(t: Float): Float = if (t >= 1f) 1f else t * (.92f + t * (1.16f - 1.08f * t))

    class Track(val height: Float, val pitch: Float, val top: Float, val inset: Float,
                val shelves: Int, val second: Float, val captions: Float) {
        val first = top + (if (shelves == 2) second else 0f) + pitch + captions
        private val head = 22f
        private val landing = minOf(first - top + inset + 21f, height - 54f - pitch)
        private fun capacity(start: Float) = ((height - 47f - start) / pitch).toInt().coerceAtLeast(1)
        private val perPage = capacity(head)
        val entry = (first - landing).coerceAtLeast(1f)
        private val lower = first - head
        val firstRows = capacity(landing)
        val firstBottom = landing + pitch * firstRows
        val bottom = head + pitch * perPage
        fun limit(offset: Float): Float {
            val f = ((offset - entry) / (lower - entry).coerceAtLeast(1f)).coerceIn(0f, 1f)
            return firstBottom + (bottom - firstBottom) * f
        }
        fun target(step: Int, total: Int): Float {
            if (step <= 0) return 0f
            val row = minOf(step, total - shelves)
            if (row <= 0) return 0f
            if (row <= firstRows) return entry
            val skip = (row - perPage).coerceAtLeast(0)
            return lower + pitch * skip
        }
        fun slot(row: Int) = when {
            row == 0 -> top
            row < shelves -> top + second
            else -> first + (row - shelves) * pitch
        }
    }

    fun footer(fraction: Float): Float {
        val p = ((fraction - .5f) / .46f).coerceIn(0f, 1f)
        return p * p * (3f - 2f * p)
    }
    fun mist(fraction: Float): Float {
        val p = ((fraction - .06f) / .88f).coerceIn(0f, 1f)
        return p * p * (3f - 2f * p)
    }
    fun normalizeShape(value: Int) = if (value in 0..2) value else 0
    // Fit a wide TV banner inside the mask. CLAMP extends the edge colours into the padding.
    fun artScale(w: Int, h: Int, srcW: Int, srcH: Int, shape: Int): Float {
        val fit = minOf(w.toFloat() / srcW, h.toFloat() / srcH)
        if (shape != 2) return fit
        return minOf(w, h) / kotlin.math.sqrt(srcW.toFloat() * srcW + srcH.toFloat() * srcH)
    }
    // A single large continuous corner per mask. Never reapply retired compact preferences.
    fun corner(width: Float, shape: Int) = width * when (normalizeShape(shape)) {
        2 -> .5f
        1 -> .278f
        else -> .215f
    }

    const val LABEL_GAP = 10f
    fun captionTravel(height: Float, scale: Float) = height * (scale - 1f).coerceAtLeast(0f) / 2f
    fun captionZoom(requested: Float, height: Float, @Suppress("UNUSED_PARAMETER") wideFrame: Boolean) =
        minOf(requested, 1f + 16f / height.coerceAtLeast(1f))

    const val LABEL_HEIGHT = 21f
    const val LABEL_PADDING = 8.5f
    const val PLATE_INSET = 32f
    const val TILE_INSET = 64f
    fun plateInset(shape: Int) = PLATE_INSET
    fun tileInset(shape: Int) = TILE_INSET
    fun plateRadius(shape: Int, size: Int) = scale(size) * when (shape) {
        2 -> 48f
        1 -> 35f
        else -> 42f
    }

    private const val FOCUS_RESERVE = .20f
    private const val RING_CLEARANCE = 13f

    const val BUBBLE_HOLD_MS = 5000L
    const val WAVE_HOLD_MS = 3000L
    const val WAVE_FADE_MS = 240
    // End tiles grow inward so their visible outer edge is the same at rest and in focus.
    fun edge(index: Int, columns: Int): Int = when (index) { 0 -> 1; columns - 1 -> -1; else -> 0 }
    fun valid(value: Int) = value in 0..2
    fun normalize(value: Int) = if (valid(value)) value else DEFAULT
    fun scale(value: Int) = when (value) { 0 -> 0.9f; 2 -> 1.1f; else -> 1f }

    /** Only vertical spacing responds to the icon preset. */
    class Shelf(
        screenHeight: Float, tileHeight: Float, size: Int, oneRow: Boolean,
        names: Boolean, peek: Boolean, plate: Boolean, largeClock: Boolean,
        minClockTop: Float = 28f, clockTop: Float = 56f,
    ) {
        private val scale = DockSize.scale(size)
        private val rowHeight = tileHeight
        private val sixInset = 6.7125f * scale
        private val pad = if (plate) 20f * scale else 0f
        val namesHeight = if (plate && names) LABEL_GAP + LABEL_HEIGHT else 0f
        val second = rowHeight + (if (plate && !names) 30f * scale else 50f) + if (plate) 2f * sixInset else 0f
        val height = 2 * pad + rowHeight + namesHeight + if (oneRow) 0f else second
        // At rest the next row peeks by exactly 12dp, regardless of the selected column count.
        private val bottom = when {
            oneRow && peek -> 62f - pad
            plate -> 37f
            oneRow -> 70f
            else -> 50f
        }
        private val fit = screenHeight - bottom - height
        val clockY = if (oneRow || !largeClock) clockTop else (fit - 152f).coerceIn(minClockTop, clockTop)
        val top = if (oneRow || !largeClock) fit else maxOf(fit, clockY + 152f)
        val lift = top - fit
        val tileInset = pad
        val gridOffset = namesHeight
    }

    fun headerClearance(lift: Float, plate: Boolean, wave: Boolean, width: Float, height: Float, bubble: Float): Float {
        val frame = if (plate) 8f else height * (FOCUS_SCALE - 1f) / 2f + 15f
        val crest = if (plate && wave) width * .09f + 4f else 0f
        return maxOf(lift + frame, crest, bubble + 4f)
    }
    fun centeredClockTop(floor: Float) = (floor - 116f).coerceIn(32f, 89f)

    // 44dp label, a 7dp gap, and clearance for the wave or an unbacked focus ring.
    fun bubbleRoom(tileWidth: Float, plate: Boolean, wave: Boolean, tileHeight: Float = tileWidth * 9f / 16f) = 51f + when {
        !plate -> tileHeight * (FOCUS_SCALE - 1f) / 2f + 11f
        wave -> tileWidth * .09f
        else -> 0f
    }
    fun tileWidth(screenWidth: Float, columns: Int, value: Int, shape: Int = 0): Float {
        // An end tile expands entirely inwards. Its full growth plus ring must fit
        // in a single gap without displacing any neighbour, even on quick repeats.
        val usable = screenWidth - 2f * tileInset(0)
        val gaps = columns - 1
        val limit = ((usable - gaps * RING_CLEARANCE) / (columns + gaps * FOCUS_RESERVE)).coerceAtLeast(1f)
        val banner = minOf(152f, limit / 1.06f)
        val scale = scale(value)
        val width = minOf(limit, banner * scale)
        if (normalizeShape(shape) == 0) return width
        return minOf(limit, (86f - 3f * (columns - 4)) * scale)
    }
    fun tileHeight(width: Float, shape: Int) = if (normalizeShape(shape) == 0) width * 9f / 16f else width
    fun tileGap(screenWidth: Float, columns: Int, value: Int, shape: Int) =
        if (columns <= 1) 0f
        else (screenWidth - 2f * tileInset(shape) - columns * tileWidth(screenWidth, columns, value, shape)) / (columns - 1)
}
