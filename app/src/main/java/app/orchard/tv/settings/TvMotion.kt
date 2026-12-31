package app.orchard.tv.settings

/** Milliseconds, shared by View and Compose. Never use visual timing to gate remote input.
 *
 * 对标 HaloTV 6.0 `settings/TvMotion.kt`。Natural 全量动效、Light 轻量、Off 关闭。
 * 档位由 [AerialSettings.lite] / reduced-motion 在接入点解析，枚举本体先落地。
 */
internal enum class TvMotion(
    val focus: Int, val page: Int, val header: Int, val grid: Int, val carry: Int,
    val dockZoom: Float, val gridZoom: Float,
) {
    Natural(150, 234, 108, 228, 340, DockSize.FOCUS_SCALE, DockSize.GRID_SCALE),
    Light(104, 156, 86, 168, 202, DockSize.FOCUS_SCALE, 1.06f),
    Off(0, 0, 0, 0, 0, 1f, 1f);

    val press get() = minOf(76, focus)
    val release get() = minOf(120, focus)
    val option get() = minOf(130, focus)
    val category get() = minOf(160, page)
    val openControls get() = minOf(180, page)
    val closeControls get() = minOf(130, page)
    fun follow(rapid: Boolean) = if (rapid) minOf(90, focus) else focus
    fun dockTravel(remaining: Float, rapid: Boolean, busy: Boolean = false): Int =
        if (this == Natural && !rapid && !busy) (240 * remaining.coerceIn(.5f, 1f)).toInt()
        else travel(remaining, rapid, busy)
    fun rowTravel(rapid: Boolean) = if (this == Natural && !rapid) 148 else follow(rapid)
    fun travel(remaining: Float, rapid: Boolean, busy: Boolean = false): Int {
        val duration = when {
            rapid -> minOf(grid, 128)
            busy -> minOf(grid, Light.grid)
            else -> grid
        }
        return (duration * remaining.coerceIn(.5f, 1f) + .5f).toInt()
    }

    // Only observe frames that are already being animated. No always-on observer.
    class Load {
        private var slow = 0
        private var until = 0L
        fun observe(gapNs: Long, now: Long) {
            if (gapNs !in 1..160_000_000L) return
            slow = if (gapNs >= 32_000_000L) slow + 1 else 0
            if (slow >= 3) until = now + 3000L
        }
        fun busy(now: Long) = now < until
    }

    fun zoom(index: Int, columns: Int) = if (index in 0 until columns) dockZoom else gridZoom
    fun shift(index: Int, columns: Int, width: Float, zoom: Float = dockZoom) =
        DockSize.edge(index, columns) * width * (zoom - 1f) / 2f

    /** Per surface, no timers. Releasing a held key must not affect later touch navigation. */
    class Tempo {
        private var last = -1L
        private var burst = false
        fun direction(now: Long, repeated: Boolean) {
            burst = repeated || (last >= 0 && now - last in 0L..119L)
            last = now
        }
        fun rapid(now: Long) = burst && now - last in 0L..119L
    }
}
