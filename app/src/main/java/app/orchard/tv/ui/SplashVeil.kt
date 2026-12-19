package app.orchard.tv.ui

import android.content.Context
import android.media.MediaPlayer
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import android.view.TextureView
import android.view.ViewGroup
import android.view.View
import android.widget.FrameLayout
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.annotation.RequiresApi
import androidx.core.content.res.ResourcesCompat
import androidx.compose.ui.graphics.asAndroidPath
import app.orchard.tv.ui.components.smoothRectPath
import app.orchard.tv.R
import app.orchard.tv.ui.components.smoothCut
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.cos
import kotlin.math.sin

/**
 * 开屏的静态图: 纯黑, 中间横排着 Aerial 的图标和白色字。窗口背景([SplashBackground])和
 * 遮罩([MarkView])画的是同一份几何, 所以从窗口一可见到揭开, 中间不会有接缝。
 *
 * 字用包内的 Inter(和桌面同一套字体), 图标用应用图标, 圆角取卡片圆角的半径: 卡片画在设计稿 960
 * 宽的画布上、圆角 12dp, 也就是屏宽的 1/80, 这里按同一个比例切。
 */
/** 开屏图标自己的圆角, 按图标边长取: 比卡片圆角圆一档, 独看时不显得"方"。 */
private const val ICON_CORNER_RATIO = 0.24f

private class SplashArt(context: Context) {
    val word = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = runCatching { ResourcesCompat.getFont(context, R.font.inter) }.getOrNull()
            ?: Typeface.create("sans-serif-medium", Typeface.NORMAL)
        letterSpacing = 0.04f
    }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    /**
     * 图标: 用包里那张(品牌图标铺满整格的那一版, 见 drawable-nodpi/splash_icon.png), 不用
     * PackageManager 返回的自适应图标 —— 那个前景只占 108 画布的 37%, 放到开屏里比品牌图形小一圈。
     * 取不到就不画。
     */
    val icon: Bitmap? = runCatching {
        val d: Drawable = context.resources.getDrawable(R.drawable.splash_icon, null)!!
        val w = d.intrinsicWidth.takeIf { it > 0 } ?: 96
        val h = d.intrinsicHeight.takeIf { it > 0 } ?: 96
        Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { bmp ->
            d.setBounds(0, 0, w, h)
            d.draw(Canvas(bmp))
        }
    }.getOrNull()

    private var rounded: Bitmap? = null
    private var roundedKey = ""

    /** 切成卡片圆角的图标, 按尺寸缓存(换屏幕尺寸只做一次)。 */
    private fun roundedIcon(side: Int, radius: Float): Bitmap? {
        val src = icon ?: return null
        val key = "$side/$radius"
        if (rounded != null && roundedKey == key) return rounded
        return runCatching { smoothCut(src, side, side, radius) }
            .onSuccess { rounded = it; roundedKey = key }
            .getOrNull()
    }

    /** 图标在屏幕上的位置: 上下排版, 图标在上、字在下, 整组在屏幕中线上。 */
    class Box(val side: Float, val left: Float, val top: Float) {
        val centerX: Float get() = left + side / 2
        val centerY: Float get() = top + side / 2
    }

    private var silhouette: android.graphics.Path? = null
    private var silhouetteKey = ""

    /**
     * 图标的外形轮廓: 放大时"镜头从图标里穿过去", 洞就是这个图标。路径每帧按当前倍数在设备
     * 分辨率下光栅, 边缘干净, 不会像放大位图那样出锯齿。
     */
    internal fun silhouette(w: Float, h: Float): android.graphics.Path {
        relayout(w, h)
        val key = "$w/$h"
        if (silhouette != null && silhouetteKey == key) return silhouette!!
        val path = smoothRectPath(
            androidx.compose.ui.geometry.Rect(left, top, left + iconSide, top + iconSide),
            iconSide * ICON_CORNER_RATIO,
        ).asAndroidPath()
        silhouette = path
        silhouetteKey = key
        return path
    }

    private val textRectF = RectF()
    /** "Aerial" 在屏幕上的矩形(图标下面那一块)。 */
    internal fun textRect(w: Float, h: Float): RectF {
        relayout(w, h)
        val fm = word.fontMetrics
        textRectF.set(textLeft, baseline + fm.ascent, textLeft + textW, baseline + fm.descent)
        return textRectF
    }

    /** 图标 + 文字合在一起的外形: 字退场时桌面也从字形里透出来, 和图标一样"变透明", 不是变黑。 */
    internal fun unionSilhouette(w: Float, h: Float): android.graphics.Path {
        relayout(w, h)
        val key = "u$w/$h"
        if (union != null && unionKey == key) return union!!
        val path = android.graphics.Path(silhouette(w, h))
        val fm = word.fontMetrics
        word.getTextPath(BRAND, 0, BRAND.length, textLeft, baseline, path)
        union = path
        unionKey = key
        return path
    }

    private var union: android.graphics.Path? = null
    private var unionKey = ""

    private val iconRectF = RectF()
    /** 图标在屏幕上的矩形(上下排版后: 中间偏上那一块)。 */
    internal fun iconRect(w: Float, h: Float): RectF {
        relayout(w, h)
        iconRectF.set(left, top, left + iconSide, top + iconSide)
        return iconRectF
    }

    private var cachedW = -1f
    private var cachedH = -1f
    private var textW = 0f
    private var iconSide = 0f
    private var left = 0f
    private var top = 0f
    private var textLeft = 0f
    private var baseline = 0f

    /** "Aerial" 烤成一张白色位图: 每帧带不同 alpha 去 drawText 会让 Skia 每帧重新光栅化字形。 */
    private var wordBitmap: Bitmap? = null
    private var wordTop = 0f
    private val wordPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    private fun relayout(w: Float, h: Float) {
        if (cachedW == w && cachedH == h) return
        cachedW = w
        cachedH = h
        word.textSize = sizeOf(w, h)
        // 每帧都 measureText 要重新 shaping 一遍, 弱 GPU 上就是一卡一卡的原因; 尺寸没变就算一次。
        textW = word.measureText(BRAND)
        // 横排: 图标在左、字在右, 整组在屏幕正中间; 两者垂直居中对齐。
        iconSide = word.textSize * 1.15f
        val gap = word.textSize * 0.42f
        val total = iconSide + gap + textW
        left = w / 2f - total / 2f
        textLeft = left + iconSide + gap
        top = h / 2f - iconSide / 2f
        val fm = word.fontMetrics
        // 让文字的大写中线对齐图标中线: 基线 = 中线 + (ascent + descent) / 2 的相反数。
        baseline = h / 2f - (fm.ascent + fm.descent) / 2f
        bakeWord(w, h)
    }

    /**
     * 把 "Aerial" 画进一张位图(白字, 位置和直接 drawText 一模一样)。之后每帧只改这张图的
     * alpha: 一条带透明度的 drawText 每帧都会让 Skia 重做一遍字形光栅, 2.5 秒六十帧就是六十次。
     */
    private fun bakeWord(w: Float, h: Float) {
        val fm = word.fontMetrics
        val bw = (textW + 4f).toInt().coerceAtLeast(1)
        val bh = (fm.descent - fm.top + 4f).toInt().coerceAtLeast(1)
        val bmp = runCatching {
            Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888).also { b ->
                Canvas(b).drawText(BRAND, 2f, 2f - fm.top, word)
            }
        }.getOrNull() ?: return
        wordBitmap?.recycle()
        wordBitmap = bmp
        // 位图的 top 按基线反推(位图里画的基线是 2f - ascent)。
        wordTop = baseline + fm.top - 2f
    }

    fun box(w: Float, h: Float): Box {
        relayout(w, h)
        return Box(iconSide, left, top)
    }

    /** [fade] 管图标, [wordFade] 管文字: 开屏时文字先淡到透明, 图标留到整体放大那一段。 */
    fun drawBrand(canvas: Canvas, w: Float, h: Float, fade: Float, wordFade: Float = fade) {
        if (fade <= 0f && wordFade <= 0f) return
        relayout(w, h)
        val radius = iconSide * ICON_CORNER_RATIO
        val bmp = roundedIcon(iconSide.roundToInt(), radius)
        if (bmp != null && fade > 0f) {
            iconPaint.alpha = (fade * 255).toInt().coerceIn(0, 255)
            canvas.drawBitmap(bmp, null, RectF(left, top, left + iconSide, top + iconSide), iconPaint)
        }
        wordBitmap?.let { b ->
            wordPaint.alpha = (wordFade * 255).toInt().coerceIn(0, 255)
            canvas.drawBitmap(b, textLeft, wordTop, wordPaint)
        }
    }

    // 底色/暗角这类不动的层只烤一次; 每帧的变化都画在一张低分辨率的小图上, 最后整张放大铺屏。
    // 全屏渐变很吃填充率: 这台盒子(Mali-G31)上原来一帧要画四张 1080p 的径向渐变, 一帧几十毫秒,
    // 逐帧动画看起来就是"一格一格"的。缩到 1/3 分辨率画同一套几何, 铺开时视觉上分辨不出来。
    private var lowW = 0
    private var lowH = 0
    private var scene: Bitmap? = null
    private var sceneCanvas: Canvas? = null
    private var base: Bitmap? = null
    private var baseCanvas: Canvas? = null
    private val blitPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    /** 铺屏的目标矩形: 每帧复用, 不留垃圾给 GC。 */
    private val blitDst = RectF()

    /** 离屏小图按屏宽的 [LOW_SCALE] 取; 底色 + 暗角烤进 [base], 每帧先拷它再画色团。 */
    private fun ensureLow(w: Float, h: Float): Boolean {
        val lw = (w * LOW_SCALE).toInt().coerceAtLeast(2)
        val lh = (h * LOW_SCALE).toInt().coerceAtLeast(2)
        if (scene != null && base != null && lowW == lw && lowH == lh) return true
        runCatching {
            scene?.recycle(); base?.recycle()
            scene = Bitmap.createBitmap(lw, lh, Bitmap.Config.ARGB_8888)
            base = Bitmap.createBitmap(lw, lh, Bitmap.Config.ARGB_8888)
            sceneCanvas = Canvas(scene!!)
            baseCanvas = Canvas(base!!)
            lowW = lw
            lowH = lh
            bakeBase(lw, lh)
        }.onFailure {
            scene = null; base = null; sceneCanvas = null; baseCanvas = null
        }
        return scene != null && base != null && sceneCanvas != null && baseCanvas != null
    }

    /** 不动的那层: 四角轻暗角。底色渐变要跟着时间滑动, 所以不烤在这一层里。 */
    private fun bakeBase(lw: Int, lh: Int) {
        val c = baseCanvas ?: return
        val sf = lw.toFloat()
        val tf = lh.toFloat()
        val radius = maxOf(sf, tf)
        bgPaint.shader = android.graphics.RadialGradient(
            sf / 2f, tf / 2f, radius * 0.80f,
            intArrayOf(Color.argb(0, 0, 0, 0), Color.argb(0, 0, 0, 0), Color.argb(56, 0, 0, 0)),
            floatArrayOf(0f, 0.6f, 1f),
            android.graphics.Shader.TileMode.CLAMP,
        )
        c.drawRect(0f, 0f, sf, tf, bgPaint)
        bgPaint.shader = null
    }

    /**
     * 开屏的底色: 斜向的品牌渐变(暖橙红 → 品粉 → 紫 → 蓝紫), 上面压三块大柔光色团, 四角轻暗角。
     * [phase] 是已播放秒数: 三块色团各走一条不同周期的椭圆弧、亮度同时呼吸 —— 周期彼此不可通约,
     * 60 秒内不会回到同一张画面。标志和小字不动, 动的是背景的光。
     */
    fun drawBackdrop(canvas: Canvas, w: Float, h: Float, phase: Float = 0f) {
        if (!ensureLow(w, h)) return
        val c = sceneCanvas ?: return
        val sc = scene ?: return
        val sf = lowW.toFloat()
        val tf = lowH.toFloat()
        val radius = maxOf(sf, tf)

        // 底色: 斜向的品牌渐变, 整块颜色沿着对角线缓慢来回滑动 —— 这是"色彩流动"的主调,
        // 色团只是在它上面加光。滑到画面外的那几段由 CLAMP 兜住, 边角不会突然变黑。
        val slide = 0.20f * sin(phase * 0.58f)
        bgPaint.shader = android.graphics.LinearGradient(
            -slide * sf, -slide * tf, sf + slide * sf, tf + slide * tf,
            intArrayOf(
                Color.rgb(214, 66, 50),   // 左下: 暖橙红
                Color.rgb(196, 76, 118),  // 中段: 品粉
                Color.rgb(120, 70, 184),  // 转紫
                Color.rgb(52, 60, 176),   // 右上: 蓝紫
            ),
            floatArrayOf(0.08f, 0.42f, 0.74f, 0.94f),
            android.graphics.Shader.TileMode.CLAMP,
        )
        c.drawRect(0f, 0f, sf, tf, bgPaint)

        // 暖橙红: 下偏左, 走一个宽椭圆的弧, 周期约 6.6 秒
        val warmX = sf * (0.26f + 0.14f * sin(phase * 0.95f))
        val warmY = tf * (0.74f + 0.09f * cos(phase * 1.30f))
        val warmA = (92 + 34 * sin(phase * 0.78f)).toInt().coerceIn(50, 140)
        bgPaint.shader = android.graphics.RadialGradient(
            warmX, warmY, radius * 0.52f,
            intArrayOf(Color.argb(warmA, 255, 150, 80), Color.argb(28, 232, 96, 96), Color.argb(0, 232, 96, 96)),
            floatArrayOf(0f, 0.55f, 1f),
            android.graphics.Shader.TileMode.CLAMP,
        )
        c.drawRect(0f, 0f, sf, tf, bgPaint)

        // 品粉: 压在中间, 周期约 5.5 秒
        val pinkX = sf * (0.50f + 0.11f * cos(phase * 1.15f))
        val pinkY = tf * (0.54f + 0.08f * sin(phase * 1.42f))
        val pinkA = (70 + 28 * cos(phase * 0.92f)).toInt().coerceIn(40, 110)
        bgPaint.shader = android.graphics.RadialGradient(
            pinkX, pinkY, radius * 0.42f,
            intArrayOf(Color.argb(pinkA, 234, 124, 178), Color.argb(24, 206, 104, 160), Color.argb(0, 206, 104, 160)),
            floatArrayOf(0f, 0.55f, 1f),
            android.graphics.Shader.TileMode.CLAMP,
        )
        c.drawRect(0f, 0f, sf, tf, bgPaint)

        // 冷蓝紫: 上偏右, 周期约 7.4 秒
        val coolX = sf * (0.74f - 0.13f * cos(phase * 0.85f))
        val coolY = tf * (0.30f + 0.08f * sin(phase * 1.24f))
        val coolA = (100 + 36 * sin(phase * 0.88f + 1.2f)).toInt().coerceIn(50, 140)
        bgPaint.shader = android.graphics.RadialGradient(
            coolX, coolY, radius * 0.52f,
            intArrayOf(Color.argb(coolA, 96, 112, 238), Color.argb(30, 80, 70, 180), Color.argb(0, 80, 70, 180)),
            floatArrayOf(0f, 0.55f, 1f),
            android.graphics.Shader.TileMode.CLAMP,
        )
        c.drawRect(0f, 0f, sf, tf, bgPaint)
        bgPaint.shader = null
        // 最后压暗角: 只把最外四边压一点, 中间保持亮。
        base?.let { c.drawBitmap(it, 0f, 0f, null) }

        // 整张放大铺屏: 双线性放大把 1/3 分辨率的台阶磨平, 边缘也不会出锯齿。
        blitDst.set(0f, 0f, w, h)
        canvas.drawBitmap(sc, null, blitDst, blitPaint)
    }

    /** 屏幕下方那行小字: 桌面还在准备。图标/字下面偏下, 水平居中。 */
    fun drawHint(canvas: Canvas, w: Float, h: Float, text: String) {
        relayout(w, h)
        val d = density
        head.textSize = 18f * d
        head.alpha = 255
        val fm = head.fontMetrics
        canvas.drawText(text, w / 2f - head.measureText(text) / 2f, h - 38f * d - fm.descent, head)
    }

    private val density = context.resources.displayMetrics.density

    private val head = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = runCatching { ResourcesCompat.getFont(context, R.font.inter) }.getOrNull()
            ?: Typeface.create("sans-serif", Typeface.NORMAL)
        letterSpacing = 0f
    }

    private fun sizeOf(w: Float, h: Float): Float = min(w * 0.082f, h * 0.175f).coerceAtLeast(28f)

    private companion object {
        const val BRAND = "Aerial"
        /** 底色离屏渲染的分辨率比例: 1/3 屏宽, 铺开后看不出差别。 */
        const val LOW_SCALE = 0.34f
    }
}

/**
 * 窗口背景画的开屏图。窗口一出现(内容视图还没建好、Compose 还没组合)系统就把它铺上, 所以
 * 不会再出现"先看两秒壁纸, 然后才黑下来"——遮罩是跟着内容视图一起加进去的, 内容视图建得慢,
 * 那两秒露出来的就是上次的烘焙壁纸。
 */
class SplashBackground(context: Context) : Drawable() {
    private val art = SplashArt(context)
    private val framePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    /** 0 时整张都不画: 遮罩盖上来之后每帧再画一遍这张字, 就是白花的钱。 */
    private var alpha = 255

    override fun draw(canvas: Canvas) {
        if (alpha <= 0) return
        // 窗口背景在整棵视图树后面, 它画的标志不可能压住遮罩层 —— 它只负责"内容视图还没建好"的
        // 那几帧(冷启动开机最先看到的那一下)。过渡动画的标志仍只由 MarkView 一份负责。
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        art.drawBackdrop(canvas, w, h)
        art.drawBrand(canvas, w, h, 1f)
        art.drawHint(canvas, w, h, "桌面正在准备中")
    }

    override fun setAlpha(alpha: Int) {
        this.alpha = alpha
    }
    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) = Unit
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.OPAQUE
}

/**
 * 冷启动遮罩: 短片在上, 桌面在黑幕后面先把壁纸、底板、卡片画好; 桌面报"好了"再等半秒, 然后:
 *   ① 文字"Aerial"由白渐变为透明;
 *   ② 图标与这一组整体放大(向观众推近), 标志本身渐渐只剩形状, 桌面从标志的形状里透出来;
 *   ③ 最后一段黑幕收薄到全透明, 桌面完全落定。
 * 全程 2.5 秒。开口的形状就是标志本身(不是圆): 圆的边缘在电视的缩放/合成上会出锯齿和色带,
 * 而标志是从一开始就在画面里的那个东西, 放大它没有"多出来的一条边"。
 *
 * 动画自己按 [SystemClock] 逐帧算, 不走 ValueAnimator: 电视盒子常把开发者选项里的"动画时长
 * 缩放"关成 0, 那时 ValueAnimator 会直接跳到终点, 看起来就是"没有过渡"。
 *
 * 它是普通的 View, 不是 Compose: 早前在 setContent 前先挂一个 ComposeView 预热, 抢走了窗口
 * 唯一的 Recomposer, 摘掉之后主界面再也拿不到帧, 于是永远黑屏。
 */
/**
 * 开屏遮罩: 一块黑 + 横排的图标与字 + 一行"桌面正在准备中"。影片放完(或到硬期限)就直接
 * 让开桌面, 不做任何转场动画。
 *
 * 这里刻意不依赖任何"过渡"机制: 没有挖洞、没有后台抠帧、没有位图 alpha、没有缩放动画。
 * 之前那些做法在盒子上反复出现"洞后面是黑"、"淡出的是还没画的黑桌面", 于是看起来要么卡住
 * 要么没有过渡。现在只剩"画"和"撤"两个动作。
 */
class SplashVeil(context: Context, withVideo: Boolean = true) : FrameLayout(context) {
    private val ctx = context
    private val art = SplashArt(context)
    private val handler = Handler(Looper.getMainLooper())
    private val hint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(230, 232, 240)
        textSize = 30f
        letterSpacing = 0f
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }

    /** 有开机影片就放影片(苹果 TV 那段), 没有就只停在这张图上。 */
    val usesVideo: Boolean = withVideo && hasBootVideo(context)

    var onRevealed: (() -> Unit)? = null

    private var player: MediaPlayer? = null
    private var playerSurface: Surface? = null
    private var videoView: TextureView? = null
    private var videoFrameSeen = false
    private var videoEnded = false
    /** 影片起不来(编码不支持/文件坏了/迟迟不出帧)。 */
    private var broken = false
    private var removingVideo = false
    private var hardCapArmed = false

    private var finishing = false
    private var removed = false

    // 背景辉光的缓动动画: 不走 ValueAnimator(盒子上动画缩放可能被关成 0), 主线程 Handler 逐帧 invalidate。
    private var animStart = 0L
    private var animScheduled = false
    private val animTick: Runnable = Runnable {
        if (finished()) { animScheduled = false; return@Runnable }
        invalidate()
        handler.postDelayed(animTick, FRAME_MS_TICK)
    }

    init {
        setWillNotDraw(false)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (usesVideo && videoView == null && !broken && !finishing) attachVideo()
        // 全局硬期限: 不管影片准没准备起来, 到点就撤。
        if (!hardCapArmed) {
            hardCapArmed = true
            handler.postDelayed({ if (!finished()) finishSoon(force = true) }, HARD_CAP_MS)
        }
        // 背景的流动和有没有影片无关: 影片出帧后 onDraw 早退, 这里是给"影片没出帧、画的是
        // 我们这套渐变"的时候跑的 —— 原来只在 !usesVideo 时启动, 这台盒子带着 boot.mp4,
        // 于是 phase 一直是 0, 背景完全静止(用户反馈"色彩流动不明显、不丝滑")。
        if (!animScheduled) {
            animStart = SystemClock.elapsedRealtime()
            animScheduled = true
            handler.post(animTick)
        }
    }

    // ---------------------------------------------------------------- 影片

    private fun attachVideo() {
        val tv = TextureView(ctx)
        // 不透明的话, 影片还没出帧时它就是一块死黑, 把下面我们画的标志盖掉。
        tv.isOpaque = false
        videoView = tv
        addView(tv, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) = startPlayer(tv)
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = fitVideo(tv)
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                releasePlayer()
                return true
            }
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
                if (!videoFrameSeen) {
                    videoFrameSeen = true
                    fitVideo(tv)
                }
            }
        }
        // 2.5 秒还没出第一帧就别耗着: 当它坏了, 直接露出桌面。
        handler.postDelayed({
            if (!videoFrameSeen && !videoEnded && !finishing) {
                broken = true
                releasePlayer()
                videoView?.let { removeView(it) }
                videoView = null
                finishSoon(force = true)
            }
        }, VIDEO_FIRST_FRAME_MS)
    }

    private fun startPlayer(tv: TextureView) {
        val st = tv.surfaceTexture ?: return
        releasePlayer()
        val mp = MediaPlayer()
        player = mp
        runCatching {
            st.setDefaultBufferSize(1920, 1080)
            ctx.assets.openFd(VIDEO_ASSET).use { afd ->
                mp.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
            }
            val sf = Surface(st)
            playerSurface = sf
            mp.setSurface(sf)
            mp.setOnInfoListener { _, what, _ ->
                if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) videoFrameSeen = true
                false
            }
            mp.setVolume(0f, 0f)
            mp.isLooping = false
            mp.setOnPreparedListener { p ->
                p.start()
                // 影片尾巴前 1.2 秒先让壁纸/预览开工: 撤遮罩时后面已经是真画面。
                val tail = (p.duration - 1200).coerceAtLeast(0)
                handler.postDelayed({ BootVeil.revealed = true }, tail.toLong())
                fitVideo(tv)
            }
            mp.setOnCompletionListener { endVideo() }
            // 硬期限: completion 回调在某些盒子上不回来, 到点自己收。
            val hold = (runCatching { mp.duration }.getOrDefault(5000) + 400).coerceIn(1500, 8000)
            handler.postDelayed({ if (!videoEnded && !finished()) endVideo() }, hold.toLong())
            mp.prepareAsync()
        }.onFailure {
            broken = true
            videoView = null
            finishSoon(force = true)
        }
    }

    /** 影片按"铺满屏幕、居中裁切"缩放, 不是拉伸。 */
    private fun fitVideo(tv: TextureView) {
        val p = player ?: return
        val vw = p.videoWidth.takeIf { it > 0 } ?: return
        val vh = p.videoHeight
        if (vh <= 0) return
        val s = maxOf(width.toFloat() / vw, height.toFloat() / vh)
        val m = android.graphics.Matrix()
        m.setScale(s, s, vw / 2f, vh / 2f)
        m.postTranslate((width - vw * s) / 2f, (height - vh * s) / 2f)
        tv.setTransform(m)
    }

    private fun releasePlayer() {
        val p = player
        player = null
        if (p != null) runCatching {
            p.setSurface(null)
            p.reset()
            p.release()
        }
        runCatching { playerSurface?.release() }
        playerSurface = null
    }

    private fun endVideo() {
        if (videoEnded || removingVideo) return
        removingVideo = true
        videoEnded = true
        player?.let { p ->
            player = null
            runCatching { p.setSurface(null) }
            Thread { runCatching { p.release() } }.start()
        }
        runCatching { playerSurface?.release() }
        playerSurface = null
        // 影片停的那一帧就停在那儿, 直接撤掉遮罩。
        videoView?.let { v -> (v.parent as? ViewGroup)?.removeView(v) }
        videoView = null
        removingVideo = false
        finishSoon(force = true)
    }

    // ---------------------------------------------------------------- 撤

    private fun finished(): Boolean = removed || finishing

    /** 桌面报"好了"(或影片放完): 放开桌面, 留一帧时间, 撤。 */
    fun revealNow() {
        if (finished()) return
        finishSoon()
    }

    /** 桌面报"好了"之后再等一会儿才撤: 底板和卡片刚上屏的那一下不算好光学。 */
    fun armReveal(delayMs: Long) {
        handler.postDelayed({ revealNow() }, delayMs)
    }

    fun forceFinish() {
        finishNow()
    }

    private fun finishSoon(force: Boolean = false) {
        if (finishing || removed) return
        // 有影片正在放的时候, 桌面报"好了"只是记一笔: 影片该放完再撤, 不然看半段就被切了。
        if (!force && usesVideo && !videoEnded && !broken) return
        finishing = true
        // 先把桌面放开, 让它在我们还盖着的时候画出来, 撤的时候才不会先看到一块黑。
        BootVeil.revealed = true
        handler.postDelayed({ finishNow() }, LEAD_MS)
    }

    private fun finishNow() {
        if (removed) return
        removed = true
        finishing = true
        animScheduled = false
        handler.removeCallbacks(animTick)
        runCatching { releasePlayer() }
        videoView = null
        BootVeil.revealed = true
        BootVeil.settled = true
        (parent as? ViewGroup)?.removeView(this)
        onRevealed?.invoke()
    }

    // ---------------------------------------------------------------- 画

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        // 影片真的出帧了: 画面在 TextureView 里, 这里让开。
        if (usesVideo && !broken && videoFrameSeen && videoView != null) return
        val phase = if (animStart == 0L) 0f else (SystemClock.elapsedRealtime() - animStart) / 1000f
        art.drawBackdrop(canvas, w, h, phase)
        art.drawBrand(canvas, w, h, 1f)
        drawHint(canvas, w, h)
    }

    /**
     * "桌面正在准备中": 放在桌面的轻提示(直播切换/回退那种玻璃胶囊)同一高度 —— 底部 28dp 再加
     * 10dp 内边距, 水平居中、14sp。这样开屏撤掉时那行字和桌面的提示是同一条线, 不会有跳动。
     */
    private fun drawHint(canvas: Canvas, w: Float, h: Float) {
        val text = HINT
        val d = resources.displayMetrics.density
        hint.textSize = 18f * d
        val fm = hint.fontMetrics
        val baseline = h - (28f + 10f) * d - fm.descent
        canvas.drawText(text, w / 2f - hint.measureText(text) / 2f, baseline, hint)
    }

    companion object {
        /** 开机影片放在 assets 里: 有它就放影片, 没有就只停在静态图上。 */
        const val VIDEO_ASSET = "boot.mp4"

        /** 桌面下方那行小字。 */
        private const val HINT = "桌面正在准备中"

        /** 背景流动的逐帧间隔: 30fps。离屏 1/3 分辨率渲染, 这个间隔撑得住。 */
        private const val FRAME_MS_TICK = 33L

        /** 影片迟迟不出第一帧就认为它坏了。 */
        private const val VIDEO_FIRST_FRAME_MS = 2500L

        /** 从挂上遮罩算起, 最多停这么久。 */
        private const val HARD_CAP_MS = 10_000L

        /** 放开桌面到撤掉遮罩之间留的时间: 给壁纸/卡片画第一帧。 */
        private const val LEAD_MS = 260L

        fun hasBootVideo(context: Context): Boolean =
            runCatching { context.assets.list("")?.contains(VIDEO_ASSET) == true }.getOrDefault(false)
    }
}

/**
 * 把开屏那套静态视觉(渐变背景 + 品牌图标 + "Aerial" 字 + 底部提示)烤成一张位图,
 * 供直播切源过渡幕复用: 烤图只做一次, 切换时零解码、零滞后。
 * 开屏自己的提示仍是"桌面正在准备中"; 直播场景由调用方传"直播正在准备中"。
 */
internal fun bakeSplashBitmap(context: Context, hint: String, phase: Float = 0f): Bitmap? {
    val dm = context.resources.displayMetrics
    val w = dm.widthPixels
    val h = dm.heightPixels
    if (w <= 0 || h <= 0) return null
    return runCatching {
        val art = SplashArt(context)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        art.drawBackdrop(c, w.toFloat(), h.toFloat(), phase)
        art.drawBrand(c, w.toFloat(), h.toFloat(), 1f)
        art.drawHint(c, w.toFloat(), h.toFloat(), hint)
        bmp
    }.getOrNull()
}

object BootVeil {
    /** 每挂一次遮罩 +1: HomeScreen 里的揭罩轮询按它重启, 热启动也会重新跑一遍。 */
    var generation by mutableStateOf(0)

    private var veil: SplashVeil? = null
    private var armed = false
    private var signaled = false

    /**
     * 冷启动遮罩已经揭开(冷启动动画跑完)。VideoWallpaper / ChannelFocusPreview 这种要抢
     * 硬件解码器的东西, 在它变 true 之前不起播 —— 盒子上同时起两个解码器再叠过渡动画就是卡的来源。
     * 非冷启动(从应用/屏保回来)由 MainActivity 直接置 true。
     */
    var revealed by mutableStateOf(false)

    /**
     * 遮罩已彻底从画面移除(finishNow 移除 View 之后)。与 [revealed] 不同: revealed 在遮罩
     * 准备淡出、热启动开场时就会置真, 那时画面仍被盖着; 音量必须等遮罩真正不可见再放开,
     * 否则开场标志动画期间会漏出壁纸声音。
     */
    var settled by mutableStateOf(false)

    /**
     * 开机时 Activity 会先后建两次(先解锁前那次只铺一张图, 解锁后再真正启动), 所以不能靠
     * savedInstanceState 判断要不要盖开屏 —— 看这个标志: 还没显示过桌面就盖。
     */
    var desktopShown = false
        private set

    fun attach(v: SplashVeil) {
        veil = v
        armed = false
        signaled = false
        settled = false
        generation++
    }

    fun hasArmed(): Boolean = armed

    /** 桌面画完第一帧: 记下"显示过了", 并约好 [delayMs] 之后揭开。 */
    fun arm(delayMs: Long) {
        desktopShown = true
        // 没有影片时: 先把壁纸/预览放起来, 遮罩还盖着(看不见), 这 1.5 秒足够解码器出第一帧。
        // 否则过渡时"洞"里透出来的是一块还没起播的黑 SurfaceView —— 图标淡掉像在黑底上放大。
        // 有影片时不能提前起: 两个解码器一起跑, 影片会卡; 影片自己在尾巴前 1.2 秒才放它们开工。
        // 没有遮罩时(解锁前那次窗口/关了遮罩)不动 revealed: 那一下会把状态留给真正的启动,
        // 冷启动就跳过揭罩、提前起壁纸了。
        if (veil != null && veil?.usesVideo != true) revealed = true
        if (armed || signaled) return
        armed = true
        veil?.armReveal(delayMs)
    }

    /** 只放开桌面内容(壁纸/直播预览开工), 遮罩还盖着 —— 直播预览要出帧才能判断撤的时机。 */
    fun revealContent() {
        if (!revealed) revealed = true
    }

    /** 兜底: 桌面一直没报"好了"也把黑幕揭开。 */
    fun reveal() {
        if (signaled) return
        signaled = true
        veil?.revealNow()
    }
}
