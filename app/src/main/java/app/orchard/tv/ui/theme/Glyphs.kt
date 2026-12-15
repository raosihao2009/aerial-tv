package app.orchard.tv.ui.theme

import android.graphics.Bitmap
import android.util.LruCache
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.roundToInt

/**
 * Aerial's glyphs: filled Material Symbols Rounded (GlyphPaths), whose soft, even weight sits
 * closest to SF Symbols among icons an Android app may ship (SF Symbols are licensed for Apple
 * platforms only). Vector paths, rasterized at each UI size, in a square box.
 */
enum class Glyph { Folder, Pencil, Wifi, Ethernet, Offline, Gear, Input, Speaker, SpeakerMuted, Switches, EyeSlash, Move, Info, Trash, ChevronRight, ChevronLeft, Check, Hdmi, Antenna, Av, Sun, Photo, Play, Bag, CloudSun, Calendar, Cast, Shield, Globe, Moon, Cloud, CloudRain, CloudLightRain, CloudHeavyRain, CloudStorm, CloudSnow, CloudFog, CloudBolt, Download, Power, Usb, Home, Kids, Sliders, Speed, Area, Opacity, FontSize, DanmuToggle, DanmuSend, AutoImmersive }

@Composable
fun GlyphIcon(glyph: Glyph, color: Color, size: Dp, modifier: Modifier = Modifier, level: Float = 1f, switchOn: Boolean? = null) {
    val data = when {
        switchOn != null && glyph == Glyph.DanmuToggle -> if (switchOn) SPECIAL_DANMU_ON else SPECIAL_DANMU_OFF
        switchOn != null && glyph == Glyph.AutoImmersive -> if (switchOn) SPECIAL_IMMERSIVE_ON else SPECIAL_IMMERSIVE_OFF
        else -> glyphPath(glyph, level)
    }
    Box(modifier.size(size).drawWithCache {
        val w = this.size.width.roundToInt().coerceAtLeast(1)
        val h = this.size.height.roundToInt().coerceAtLeast(1)
        val key = Triple(data, w, h)
        val image = glyphImages.get(key) ?: glyphImage(data, w, h).also { glyphImages.put(key, it) }
        onDrawBehind { drawImage(image, colorFilter = ColorFilter.tint(color)) }
    })
}

/** [level] picks the variant of Wi-Fi (signal) and Speaker (volume): 0 to 1. */
fun DrawScope.drawGlyph(glyph: Glyph, color: Color, level: Float = 1f) = drawGlyph(glyphPath(glyph, level), color)

private fun glyphPath(glyph: Glyph, level: Float): String? {
    return when (glyph) {
        Glyph.Wifi -> when {
            level < 0.34f -> GlyphPaths.WIFI_1
            level < 0.67f -> GlyphPaths.WIFI_2
            else -> GlyphPaths.WIFI
        }
        Glyph.Ethernet -> GlyphPaths.LAN
        Glyph.Offline -> GlyphPaths.WIFI_OFF
        Glyph.Gear -> GlyphPaths.SETTINGS
        Glyph.Input -> GlyphPaths.INPUT
        Glyph.Speaker -> when {
            level <= 0.01f -> GlyphPaths.VOLUME_MUTE
            level < 0.5f -> GlyphPaths.VOLUME_DOWN
            else -> GlyphPaths.VOLUME_UP
        }
        Glyph.SpeakerMuted -> GlyphPaths.VOLUME_OFF
        Glyph.Switches -> SPECIAL_SWITCHES
        Glyph.Sliders -> SPECIAL_SLIDERS
        Glyph.Speed -> SPECIAL_SPEED
        Glyph.Area -> SPECIAL_AREA
        Glyph.Opacity -> SPECIAL_OPACITY
        Glyph.FontSize -> SPECIAL_FONT
        Glyph.DanmuToggle -> SPECIAL_DANMU_TOGGLE
        Glyph.DanmuSend -> GlyphPaths.SEND
        Glyph.AutoImmersive -> SPECIAL_IMMERSIVE
        Glyph.EyeSlash -> GlyphPaths.VISIBILITY_OFF
        Glyph.Move -> GlyphPaths.OPEN_WITH
        Glyph.Folder -> GlyphPaths.FOLDER
        Glyph.Pencil -> GlyphPaths.EDIT
        Glyph.Info -> GlyphPaths.INFO
        Glyph.Trash -> GlyphPaths.DELETE
        Glyph.ChevronRight -> GlyphPaths.CHEVRON_RIGHT
        Glyph.ChevronLeft -> GlyphPaths.CHEVRON_LEFT
        Glyph.Check -> GlyphPaths.CHECK
        Glyph.Hdmi -> GlyphPaths.HDMI
        Glyph.Antenna -> GlyphPaths.ANTENNA
        Glyph.Av -> GlyphPaths.COMPONENT
        Glyph.Sun -> GlyphPaths.LIGHT_MODE
        Glyph.Photo -> GlyphPaths.IMAGE
        Glyph.Play -> GlyphPaths.PLAY_CIRCLE
        Glyph.Bag -> GlyphPaths.SHOPPING_BAG
        Glyph.CloudSun -> GlyphPaths.PARTLY_CLOUDY_DAY
        Glyph.Calendar -> GlyphPaths.CALENDAR_MONTH
        Glyph.Cast -> GlyphPaths.CAST
        Glyph.Shield -> GlyphPaths.VERIFIED_USER
        Glyph.Globe -> GlyphPaths.LANGUAGE
        Glyph.Moon -> GlyphPaths.BEDTIME
        Glyph.Cloud -> GlyphPaths.CLOUD
        Glyph.CloudRain -> GlyphPaths.RAINY
        Glyph.CloudLightRain -> GlyphPaths.LIGHT_RAINY
        Glyph.CloudHeavyRain -> GlyphPaths.HEAVY_RAINY
        Glyph.CloudStorm -> GlyphPaths.STORM_RAINY
        Glyph.CloudSnow -> GlyphPaths.WEATHER_SNOWY
        Glyph.CloudFog -> GlyphPaths.FOGGY
        Glyph.CloudBolt -> GlyphPaths.THUNDERSTORM
        Glyph.Download -> GlyphPaths.DOWNLOAD
        Glyph.Power -> GlyphPaths.POWER
        Glyph.Usb -> GlyphPaths.USB
        Glyph.Home -> GlyphPaths.HOME
        Glyph.Kids -> GlyphPaths.KIDS
    }
}

/** Drawn geometry, not a Material path: these are laid out at the final pixel size. */
private const val SPECIAL_SWITCHES = "@switches"
private const val SPECIAL_SLIDERS = "@sliders"
private const val SPECIAL_SPEED = "@speed"
private const val SPECIAL_AREA = "@area"
private const val SPECIAL_OPACITY = "@opacity"
private const val SPECIAL_FONT = "@font"
private const val SPECIAL_DANMU_TOGGLE = "@danmu-toggle"
private const val SPECIAL_DANMU_ON = "@danmu-on"
private const val SPECIAL_DANMU_OFF = "@danmu-off"
private const val SPECIAL_IMMERSIVE = "@immersive"
private const val SPECIAL_IMMERSIVE_ON = "@immersive-on"
private const val SPECIAL_IMMERSIVE_OFF = "@immersive-off"

private fun DrawScope.drawGlyph(data: String?, color: Color) {
    val s = size.minDimension
    when (data) {
        SPECIAL_SWITCHES -> {
            drawPath(switches.getOrPut(s) { switchesPath(s) }, color)
            return
        }
        SPECIAL_SLIDERS -> {
            drawPath(sliders.getOrPut(s) { slidersPath(s) }, color)
            return
        }
        SPECIAL_SPEED -> {
            drawSpeedDial(s, color)
            return
        }
        SPECIAL_AREA -> {
            drawArea(s, color)
            return
        }
        SPECIAL_OPACITY -> {
            drawOpacity(s, color)
            return
        }
        SPECIAL_FONT -> {
            drawFont(s, color)
            return
        }
        SPECIAL_DANMU_TOGGLE -> {
            drawDanmuToggle(s, color, null)
            return
        }
        SPECIAL_DANMU_ON -> {
            drawDanmuToggle(s, color, true)
            return
        }
        SPECIAL_DANMU_OFF -> {
            drawDanmuToggle(s, color, false)
            return
        }
        SPECIAL_IMMERSIVE -> {
            drawImmersive(s, color, null)
            return
        }
        SPECIAL_IMMERSIVE_ON -> {
            drawImmersive(s, color, true)
            return
        }
        SPECIAL_IMMERSIVE_OFF -> {
            drawImmersive(s, color, false)
            return
        }
        null -> return
    }
    val path = parsed.getOrPut(data) { PathParser().parsePathString(data).toPath() }
    // The symbols' box runs from y = -960 to 0.
    scale(s / 960f, pivot = Offset.Zero) {
        translate(0f, 960f) { drawPath(path, color) }
    }
}

/**
 * The KKTV U86V9 leaves hardware paths jagged. Rasterize UI glyphs once on the CPU at twice their
 * display size, then downsample. A white mask can be tinted without baking every focus color;
 * bitmap generation for app tiles still draws paths directly.
 */
private fun glyphImage(data: String?, w: Int, h: Int): ImageBitmap {
    val large = ImageBitmap(w * 2, h * 2)
    // Snap Switches' geometry at the final size, before scaling the canvas for antialiasing.
    CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(large), Size(w.toFloat(), h.toFloat())) {
        scale(2f, pivot = Offset.Zero) { drawGlyph(data, Color.White) }
    }
    val small = Bitmap.createScaledBitmap(large.asAndroidBitmap(), w, h, true)
    val immutable = small.copy(Bitmap.Config.ARGB_8888, false)
    small.recycle()
    large.asAndroidBitmap().recycle()
    return immutable.asImageBitmap()
}

private val glyphImages = object : LruCache<Triple<String?, Int, Int>, ImageBitmap>(2 * 1024 * 1024) {
    override fun sizeOf(key: Triple<String?, Int, Int>, value: ImageBitmap) = value.width * value.height * 4
}

// Tiles are drawn off the main thread while the UI draws glyphs on it.
private val parsed = java.util.concurrent.ConcurrentHashMap<String, Path>()
private val switches = java.util.concurrent.ConcurrentHashMap<Float, Path>()
private val sliders = java.util.concurrent.ConcurrentHashMap<Float, Path>()

/**
 * Two toggles, the Control Center glyph, as SF Symbols' switch.2 draws it (Material has no close
 * match): an outlined track with its knob solid on the left over a solid track with its knob cut
 * out on the right. At 17dp it is 34 px on a 1080p UI, so every edge is placed on whole pixels and
 * the tracks keep a clear gap; the earlier strokes fell between pixels and the tracks ran together
 * (Xiaomi MiTV-MFTR0). One path, so a translucent color does not darken where parts overlap.
 */
private fun switchesPath(s: Float): Path {
    val line = maxOf(1f, kotlin.math.round(s / 16f))
    val h = kotlin.math.round(s * 0.36f)
    val gap = kotlin.math.round(s * 0.12f)
    val left = kotlin.math.round(s * 0.04f)
    val right = s - left
    val top = kotlin.math.round((s - 2 * h - gap) / 2f)
    val bottom = top + h + gap
    val r = h / 2f
    fun pill(l: Float, t: Float, w: Float, ht: Float) = Path().apply {
        addRoundRect(androidx.compose.ui.geometry.RoundRect(l, t, l + w, t + ht, CornerRadius(ht / 2f)))
    }
    fun disc(cx: Float, cy: Float, radius: Float) = Path().apply {
        addOval(androidx.compose.ui.geometry.Rect(cx - radius, cy - radius, cx + radius, cy + radius))
    }
    val outline = Path.combine(
        PathOperation.Difference,
        pill(left, top, right - left, h),
        pill(left + line, top + line, right - left - 2 * line, h - 2 * line),
    )
    val upper = Path.combine(PathOperation.Union, outline, disc(left + r, top + r, r))
    val lower = Path.combine(PathOperation.Difference, pill(left, bottom, right - left, h), disc(right - r, bottom + r, r - line))
    return Path.combine(PathOperation.Union, upper, lower)
}

/**
 * 个性化的图标, 和手机页底部那颗是同一个字形: 三根横条, 每根上面各一颗滑钮(分别在 15/8.7/16.4 的
 * 位置, 从 24 格设计稿原样搬来)。原来画的是人像, 用户比对手机页后要求换成这个滑块。
 * 细横条在电视上必须落在整像素、并且留得住厚度, 否则远看就是一段虚线, 所以厚度与半径先按最终
 * 像素取整, 不用浮点。
 */
private fun slidersPath(s: Float): Path {
    val line = kotlin.math.max(2f, kotlin.math.round(s * 0.075f))   // 横条厚度 1.8/24
    val knobR = kotlin.math.max(line, kotlin.math.round(s * 0.092f)) // 滑钮半径 2.2/24
    // 滑钮两侧让开的空要比钮自己的半径再多 1px, 否则横条正好贴到钮上, 远看就是一个"十"字。
    val gap = knobR + kotlin.math.max(1f, kotlin.math.round(s * 0.03f))
    val left = kotlin.math.round(s * 0.167f)                        // 4/24
    val right = kotlin.math.round(s * 0.833f)                       // 20/24
    val rows = listOf(
        kotlin.math.round(s * 0.292f) to kotlin.math.round(s * 0.625f),   // y=7, 钮在 15
        kotlin.math.round(s * 0.500f) to kotlin.math.round(s * 0.363f),   // y=12, 钮在 8.7
        kotlin.math.round(s * 0.708f) to kotlin.math.round(s * 0.683f),   // y=17, 钮在 16.4
    )
    val path = Path()
    for ((cy, kx) in rows) {
        // 滑钮两侧各留一段横条, 中间的钮单独一颗: 三段互不重叠, 直接拼进一条路径。
        for (range in listOf(left to (kx - gap), (kx + gap) to right)) {
            val (x0, x1) = range
            if (x1 - x0 < line) continue
            path.addRoundRect(
                androidx.compose.ui.geometry.RoundRect(
                    x0, cy - line / 2f, x1, cy + line / 2f, CornerRadius(line / 2f),
                ),
            )
        }
        path.addOval(
            androidx.compose.ui.geometry.Rect(kx - knobR, cy - knobR, kx + knobR, cy + knobR),
        )
    }
    return path
}

/**
 * 弹幕速度表盘: 上半弧刻度 + 斜向指针 + 圆心点, 表示滚动快慢。和音量喇叭无关。
 * 描边按最终像素取整, 避免远看细成一段虚线。
 */
private fun DrawScope.drawSpeedDial(s: Float, color: Color) {
    val stroke = kotlin.math.max(1f, kotlin.math.round(s * 0.083f))
    val cx = s / 2f
    val cy = s * 0.64f
    val r = s * 0.33f
    drawArc(
        color = color,
        startAngle = 180f,
        sweepAngle = 180f,
        useCenter = false,
        topLeft = Offset(cx - r, cy - r),
        size = Size(r * 2f, r * 2f),
        style = Stroke(stroke),
    )
    val tip = Offset(cx + r * 0.62f, cy - r * 0.62f)
    drawLine(
        color = color,
        start = Offset(cx, cy),
        end = tip,
        strokeWidth = stroke,
        cap = StrokeCap.Round,
    )
    drawCircle(color, radius = stroke * 0.9f, center = Offset(cx, cy))
}

/**
 * 显示区域: 竖屏外框描边 + 下半段填充条, 表示弹幕在屏幕上的覆盖范围。
 * 描边按最终像素取整, 避免远看细成虚线。
 */
private fun DrawScope.drawArea(s: Float, color: Color) {
    val stroke = kotlin.math.max(1f, kotlin.math.round(s * 0.07f))
    val l = kotlin.math.round(s * 0.18f)
    val t = kotlin.math.round(s * 0.12f)
    val r = kotlin.math.round(s * 0.82f)
    val b = kotlin.math.round(s * 0.88f)
    val frameOuter = Path().apply {
        addRoundRect(androidx.compose.ui.geometry.RoundRect(l, t, r, b, CornerRadius(s * 0.12f)))
    }
    val frameInner = Path().apply {
        addRoundRect(
            androidx.compose.ui.geometry.RoundRect(
                l + stroke, t + stroke, r - stroke, b - stroke,
                CornerRadius(kotlin.math.max(0f, s * 0.12f - stroke)),
            ),
        )
    }
    val frame = Path.combine(PathOperation.Difference, frameOuter, frameInner)
    val fillTop = kotlin.math.round(s * 0.55f)
    val fill = Path().apply {
        addRoundRect(
            androidx.compose.ui.geometry.RoundRect(
                l, fillTop, r, b - stroke, CornerRadius(s * 0.06f),
            ),
        )
    }
    drawPath(Path.combine(PathOperation.Union, frame, fill), color)
}

/**
 * 不透明度: 睁眼轮廓(横向椭圆描边) + 实心瞳孔, 区分于被划掉的闭眼。
 */
private fun DrawScope.drawOpacity(s: Float, color: Color) {
    val stroke = kotlin.math.max(1f, kotlin.math.round(s * 0.07f))
    val cx = s / 2f
    val cy = s / 2f
    val rx = s * 0.36f
    val ry = s * 0.22f
    drawOval(
        color = color,
        topLeft = Offset(cx - rx, cy - ry),
        size = Size(rx * 2f, ry * 2f),
        style = Stroke(stroke),
    )
    drawCircle(color, radius = stroke * 1.5f, center = Offset(cx, cy))
}

/**
 * 字体大小: 一大一小两个 A 并排, 笔画圆角收尾, 表示字号档位。
 */
private fun DrawScope.drawFont(s: Float, color: Color) {
    val stroke = kotlin.math.max(1.5f, kotlin.math.round(s * 0.085f))
    fun a(ax: Float, topY: Float, botY: Float, halfW: Float, barY: Float) {
        val apex = Offset(ax, topY)
        val left = Offset(ax - halfW, botY)
        val right = Offset(ax + halfW, botY)
        drawLine(color, apex, left, strokeWidth = stroke, cap = StrokeCap.Round)
        drawLine(color, apex, right, strokeWidth = stroke, cap = StrokeCap.Round)
        drawLine(
            color,
            Offset(ax - halfW * 0.55f, barY),
            Offset(ax + halfW * 0.55f, barY),
            strokeWidth = stroke, cap = StrokeCap.Round,
        )
    }
    a(ax = s * 0.30f, topY = s * 0.16f, botY = s * 0.84f, halfW = s * 0.20f, barY = s * 0.62f)
    a(ax = s * 0.78f, topY = s * 0.42f, botY = s * 0.84f, halfW = s * 0.14f, barY = s * 0.68f)
}

/**
 * 内嵌迷你开关: 贴在主图标右下角外缘, 轨道描边 + 滑块实心, 与主图标同色; 开态滑块靠右、
 * 关态靠左。本身不带填充底色, 作为主图标的线条元素存在, 不形成独立浮层角标。
 */
private fun DrawScope.drawEmbeddedSwitch(s: Float, color: Color, open: Boolean) {
    val w = kotlin.math.max(1f, kotlin.math.round(s * 0.055f))
    val tw = kotlin.math.round(s * 0.36f)
    val th = kotlin.math.round(s * 0.16f)
    val x0 = kotlin.math.round(s * 0.56f)
    val y0 = kotlin.math.round(s * 0.66f)
    val r = th * 0.30f
    drawRoundRect(
        color = color,
        topLeft = Offset(x0, y0),
        size = Size(tw, th),
        cornerRadius = CornerRadius(th / 2f),
        style = Stroke(w),
    )
    val kx = if (open) x0 + tw - r else x0 + r
    drawCircle(color = color, radius = r, center = Offset(kx, y0 + th / 2f))
}

/**
 * 弹幕开关: 实心圆角对话气泡(左下尖尾), 气泡内两条镂空文字横条。整体实心填充, 与桌面其他
 * Material 实心图标同量级; 不再用细描边空心, 避免远看单薄、和实心块摆在一起风格脱节。
 * switchOn 非空时在右下角内嵌一枚迷你开关线条。
 */
private fun DrawScope.drawDanmuToggle(s: Float, color: Color, switchOn: Boolean? = null) {
    val line = kotlin.math.max(1f, kotlin.math.round(s * 0.08f))
    val l = kotlin.math.round(s * 0.14f)
    val t = kotlin.math.round(s * 0.16f)
    val r = kotlin.math.round(s * 0.86f)
    val b = kotlin.math.round(s * 0.70f)
    val corner = kotlin.math.round(s * 0.17f)
    val body = Path().apply {
        addRoundRect(androidx.compose.ui.geometry.RoundRect(l, t, r, b, CornerRadius(corner)))
    }
    val tail = Path().apply {
        moveTo(kotlin.math.round(s * 0.30f), b)
        lineTo(kotlin.math.round(s * 0.40f), kotlin.math.round(s * 0.90f))
        lineTo(kotlin.math.round(s * 0.48f), b)
        close()
    }
    val bubble = Path.combine(PathOperation.Union, body, tail)
    fun bar(cy: Float, x0: Float, x1: Float) = Path().apply {
        addRoundRect(
            androidx.compose.ui.geometry.RoundRect(x0, cy - line / 2f, x1, cy + line / 2f, CornerRadius(line / 2f)),
        )
    }
    val digits = Path.combine(
        PathOperation.Union,
        bar(kotlin.math.round(s * 0.38f), kotlin.math.round(s * 0.30f), kotlin.math.round(s * 0.70f)),
        bar(kotlin.math.round(s * 0.56f), kotlin.math.round(s * 0.36f), kotlin.math.round(s * 0.64f)),
    )
    drawPath(Path.combine(PathOperation.Difference, bubble, digits), color)
    if (switchOn != null) drawEmbeddedSwitch(s, color, switchOn)
}

/** 自沉浸: 正方形画面框, 框内居中一个实心元素, 表示退入纯画面观看。 */
private fun DrawScope.drawImmersive(s: Float, color: Color, switchOn: Boolean? = null) {
    val stroke = kotlin.math.max(1f, kotlin.math.round(s * 0.08f))
    val l = s * 0.16f
    val t = s * 0.16f
    val r = s * 0.84f
    val b = s * 0.84f
    drawRoundRect(
        color = color,
        topLeft = Offset(l, t),
        size = Size(r - l, b - t),
        cornerRadius = CornerRadius(s * 0.10f),
        style = Stroke(stroke),
    )
    drawCircle(
        color = color,
        radius = s * 0.115f,
        center = Offset(s / 2f, s / 2f),
    )
    if (switchOn != null) drawEmbeddedSwitch(s, color, switchOn)
}
