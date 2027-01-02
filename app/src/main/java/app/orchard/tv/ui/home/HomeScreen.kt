package app.orchard.tv.ui.home

import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent as NativeKeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateIntOffsetAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.rememberSplineBasedDecay
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.State
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.foundation.focusable
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.foundation.layout.size
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import app.orchard.tv.CcPage
import app.orchard.tv.ui.BootVeil
import app.orchard.tv.apps.SourceLooks
import app.orchard.tv.HomeViewModel
import app.orchard.tv.Overlay
import app.orchard.tv.LiveSource
import app.orchard.tv.R
import app.orchard.tv.settings.AerialSettings
import app.orchard.tv.settings.Restricted
import app.orchard.tv.settings.TvLock
import app.orchard.tv.guard.KidsWatch
import app.orchard.tv.apps.AppEntry
import app.orchard.tv.apps.LIVE_KEY_PREFIX
import app.orchard.tv.ui.control.ControlCenter
import app.orchard.tv.ui.wallpaper.SheetCovers
import app.orchard.tv.ui.wallpaper.WallpaperSheet
import app.orchard.tv.wallpaper.AerialFormats
import app.orchard.tv.wallpaper.ScreensaverMode
import app.orchard.tv.wallpaper.Wallpapers
import app.orchard.tv.ui.components.GlassToast
import app.orchard.tv.ui.components.liquidGlass
import app.orchard.tv.ui.theme.LocalReducedMotion
import app.orchard.tv.ui.theme.Motion
import app.orchard.tv.ui.theme.Type
import app.orchard.tv.ui.components.diagLayer
import androidx.compose.runtime.snapshotFlow
import app.orchard.tv.system.DiagLog
import app.orchard.tv.system.LaunchFallback
import app.orchard.tv.system.NetKind
import app.orchard.tv.system.Sounds
import app.orchard.tv.system.SystemProbe
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** The plate's distance from the bottom edge with no second row peeking: as from the sides. */
private const val SAVER_FADE_MS = 500
private const val UI_FADE_MS = 500

/** 一级菜单与屏保过渡时下沉的距离, 和屏保里卡片的 18dp 一致。 */

private val PlateMarginBottom = 30.dp

/**
 * The gap between the two rows on one plate in two-row mode, with no names under them there: the
 * 50 dp the grid keeps for names left a wide empty band across the glass, and with four a row
 * pushed the plate up into the weather line.
 */
private val ShelfRowGap = 30.dp

/**
 * Under the second row in two-row mode without a plate: its names and a margin. As much as the
 * plate's margin and padding, so with and without the plate the rows take the same height: at
 * 70 dp the rows without one stood 20 dp higher and, four a row, pushed the clock up.
 */
private val RowNameRoom = 50.dp

/** Where the large clock's date sits: just under the status pill. */
private val LargeClockTop = 80.dp

/**
 * From the large clock's top to where the shelf may start: its weather line ends some 136 dp down
 * (216 dp from the top, MiTV-MFTR0, 1.65), and a gap.
 */
private val LargeClockHeight = 152.dp

/**
 * The highest the large clock may go to make room for two rows, level with the status pill. Only
 * at the left: at the right it would run into the pill.
 */
private val LargeClockTopMin = 28.dp

/** How much taller the glass plate grows to hold the top row's names, with the second row kept clear of it. */
private val PlateNameRoom = 28.dp

/** Control Center has been drawn once in this process (HomeScreen's warm-up). */
private object ControlCenterWarmed { var done = false }

private const val CC_WARM_AFTER_MS = 3_000L

/**
 * 预览的起播等待: 卡片放大的弹簧落定(~300ms)之后再多留一段, 让"手停了、画面才动"更明显。
 * 收播单独用 [PREVIEW_EXIT_MS], 缩回去的过程本身更快, 等 800ms 会让画面赖在已经移走的卡上。
 */
internal const val PREVIEW_ENTER_MS = 800L

/** 预览的收播等待: 卡片缩回原位的动画时长, 走完就收。 */
internal const val PREVIEW_EXIT_MS = 300L

private val GridMargin = 56.dp

/** The highest the row above may sit once Home has scrolled into the grid: clear of the status pill. */
private val RowAboveTop = 72.dp

/**
 * The gap between tiles for [columns] a row (AerialSettings.homeColumns): about a fifth of a tile,
 * as tvOS keeps it when it fits six, so four or six look like five scaled rather than packed.
 */
internal fun gridGap(columns: Int): Dp = when (columns) {
    4 -> 34.dp
    6 -> 24.dp
    else -> 28.dp
}

/** A tile's width at rest on a screen [screenW] wide; TileFaces works out the same size. */
internal fun restTileWidth(screenW: Dp, columns: Int): Dp = (screenW - GridMargin * 2 - gridGap(columns) * (columns - 1)) / columns

/** Grid geometry for the screen at hand. On a 1080p TV this is a 960×540 dp canvas. */
private class GridMetrics(screenW: Dp, screenH: Dp, val columns: Int, oneRow: Boolean, plateNames: Boolean, peek: Boolean, plate: Boolean, largeClock: Boolean, clockRight: Boolean) {
    val margin = GridMargin
    val gap = gridGap(columns)
    val tileW = restTileWidth(screenW, columns)
    val tileH = tileW * 9f / 16f
    val pitchX = tileW + gap
    val pitchY = tileH + 50.dp

    /**
     * Extra room under the top row while it is the one in focus, for names on a plate grown to
     * hold them. Down in the grid the plate is gone and the rows close up to even spacing.
     */
    // 底板上始终给名字留 28dp: 只显示选中的名称时, 第一排那个名字也画在底板上,
    // 不留位置就会掉到板子外面去
    val firstGap = if (plate) PlateNameRoom else 0.dp

    /**
     * How far the second row sits under the top row in two-row mode while both are on the shelf:
     * a grid row where names go between them (no plate, or every name shown), closer on a plate
     * with none. Not the grid's row plus [firstGap]: that stacked two names' room between them.
     */
    val shelfSecond = if (plate && !plateNames) tileH + ShelfRowGap else pitchY

    /**
     * Two rows, laid from the bottom up: under the second row the plate's margin (and its names'
     * room), or without a plate room for names; then both rows.
     */
    private val twoRowFit = screenH - (if (plate) PlateMarginBottom + PlatePadV + firstGap else RowNameRoom) - shelfSecond - tileH

    /**
     * Top of the large clock: just under the status pill, left or right, in both layouts, as on the
     * lock screen. Hung from the row it floated mid-screen in one-row mode and pressed on the plate
     * in two-row mode; up here the middle of the screen stays the wallpaper's. This is the date's
     * cap top: the clock's lines are boxed to their capitals. Two rows that do not fit under it
     * (four a row with every name) take it up beside the pill, at the left.
     */
    val clockY = if (oneRow || !largeClock) LargeClockTop else
        (twoRowFit - (if (plate) PlatePadV else 0.dp) - LargeClockHeight)
            .coerceIn(if (clockRight) LargeClockTop else LargeClockTopMin, LargeClockTop)

    /** The highest two rows may start: under the large clock's weather line. What does not fit lifts in on the second row ([shelfLift]). */
    private val twoRowFloor = if (largeClock) clockY + LargeClockHeight + if (plate) PlatePadV else 0.dp else 0.dp

    /**
     * In two-row mode both rows sit low, laid from the bottom up ([twoRowFit]). In one-row mode, or
     * when every app fits in one row, the row sits low, with only the top of any second row showing
     * under the focused app's name. Every name shown changes nothing there: the names fit in the gap
     * between the rows, or on the plate, which grows by [firstGap]. Lifting the row for them as
     * well showed the second row nearly three times as far (issue #540).
     */
    val topRowY = when {
        // 双排: 选了"下一排/露出一点"时, 把两排整体放在让第三排上沿露出 12dp 的位置
        !oneRow && peek -> maxOf(twoRowFloor, screenH - pitchY * 2 - 12.dp - firstGap)
        !oneRow -> maxOf(twoRowFit, twoRowFloor)
        peek -> screenH - pitchY - 12.dp - firstGap
        // Nothing peeks under the row, so it goes as low as it fits: the plate as far from the
        // bottom edge as from the sides, or without a plate, room for the focused app's name.
        plate -> screenH - tileH - (PlateMarginBottom + PlatePadV) - firstGap
        else -> screenH - tileH - 70.dp
    }

    /**
     * Where a row rests once you go down into the grid: the row above stays in view, its top under
     * the status pill (28 dp down, 34 tall). Four a row are tall enough that 37% of the screen put
     * that row over the pill; six still rest at 37%, five some 5 dp lower.
     */
    val restY = maxOf(screenH * 0.37f, RowAboveTop + pitchY)
    val screenH = screenH

    /**
     * How far the grid scrolls before the shelf has given way: the clock and the plate fade over
     * it, the grid's glass comes in, the film stops past half of it. The top row's way up to
     * [restY], but never less than half a row: two rows four a row sit as high as [restY] or
     * higher, and at zero or less Home counted as scrolled past the shelf while still on it,
     * and the aerial film never played.
     */
    val collapse = (topRowY - restY).coerceAtLeast(pitchY / 2)

    /**
     * How far Home lifts, still on its shelf, for the second row in two-row mode: what did not fit
     * under the large clock, so the second row and its names clear the bottom edge. Nothing in
     * almost every layout; it used to lift whenever a name went under the second row.
     */
    // 只用于"两排塞不进时钟下面时整体上抬"; 露出下一排时 topRowY 比 twoRowFit 还高,
    // 差值会变成负数把整块往下推, 第三排就被推出屏幕(焦点到第二排时不露了) -> 不往下抬
    val shelfLift = if (oneRow) 0.dp else (topRowY - twoRowFit).coerceAtLeast(0.dp)

    /** The rows on the shelf, over the plate: the top row, and in two-row mode the second too. */
    val shelfRows = if (oneRow) 1 else 2

    fun slot(index: Int, onTop: Boolean): Pair<Dp, Dp> {
        val row = index / columns
        val y = when {
            row == 1 && onTop && shelfRows > 1 -> topRowY + shelfSecond
            else -> topRowY + pitchY * row + if (row > 0 && onTop) firstGap else 0.dp
        }
        return Pair(margin + pitchX * (index % columns), y)
    }

    fun scrollFor(row: Int, rows: Int): Dp {
        if (row <= 0) return 0.dp
        val wanted = topRowY + pitchY * row - restY
        val bottom = topRowY + pitchY * rows + 36.dp - screenH
        return minOf(wanted, maxOf(bottom, topRowY + pitchY - restY))
    }
}

/** How long the screensaver waits for the wallpaper's film to move before playing its own. */
private const val FILM_SAVER_WAIT_MS = 10_000L

/** How long the large clock's time takes back from the screensaver's corner (ShelfClock waits for it). */
internal const val CLOCK_BACK_MS = 1000

/**
 * 冷启动揭罩的兜底: 首卡一直没拿到焦点时, 最多等这么久就照撤。
 * 这台盒子(DBBOX-A2)实测 setContent 后约 8.8-9.4s 才落首卡焦点, 旧的 3s 兜底必然早于首卡,
 * 撤开时露出的是一张壁纸。10.5s 留约 1s 余量, 又必须小于 MainActivity 的冷启动 forceFinish(13s)。
 */
private const val BOOT_STEADY_FALLBACK_MS = 10_500L

@Composable
fun HomeScreen(
    vm: HomeViewModel,
    onLaunch: (AppEntry, Rect?) -> Unit,
    onOpen: (Intent) -> Unit,
    onAppInfo: (String) -> Unit,
    onUninstall: (String) -> Unit,
    onStartScreensaver: () -> Unit,
) {
    val apps = vm.apps
    val overlay = vm.overlay
    val moving = vm.movingKey
    val reduced = LocalReducedMotion.current
    val density = LocalDensity.current
    val now by rememberNow()
    val scope = rememberCoroutineScope()

    val requesters = remember { HashMap<String, FocusRequester>() }
    fun requester(key: String) = requesters.getOrPut(key) { FocusRequester() }
    val pillRequester = remember { FocusRequester() }
    val dmToggleReq = remember { FocusRequester() }
    val dmSettingsReq = remember { FocusRequester() }
    val dmSendReq = remember { FocusRequester() }
    val dmAutoImmersiveReq = remember { FocusRequester() }
    val wallpaperSoundReq = remember { FocusRequester() }
    val appContext = LocalContext.current
    val firmwareInputPanel = remember {
        SystemProbe.tclInputPanel(appContext) != null || SystemProbe.coocaaInputPanel(appContext) ||
            SystemProbe.tianciInputPanel(appContext) || SystemProbe.tclSourceManagerPanel(appContext)
    }

    // 上一个浮层: 从二级菜单回来时, 焦点要落在直播卡片上(不是右上角控制中心)
    var lastOverlay by remember { mutableStateOf<Overlay?>(null) }
    var focusedKey by remember { mutableStateOf<String?>(null) }
    // Where focus goes when the overlay closes, when that is not the tile it was on. Kept apart
    // from focusedKey: a closing menu hands focus to whatever tile lies under it first.
    var focusAfterOverlay by remember { mutableStateOf<String?>(null) }
    var indexAfterOverlay by remember { mutableStateOf(0) }
    var pillFocused by remember { mutableStateOf(false) }
    // 弹幕三按钮当前是否持焦(由 DmControlBar 回传)。
    var dmFocused by remember { mutableStateOf(false) }
    // 儿童/长辈锁屏的核心按钮是否已持焦(由 KidsLockScreen 回传)。未落位前根层兜底吃掉
    // 方向/确认键: 首帧焦点还留在下层残留卡片时, 遮罩子树不在焦点链上拦不到, 必须由整屏
    // 祖先(根预览层)截获, 避免第一下确定键落到下层应用菜单/卡片上。
    var lockFocused by remember { mutableStateOf(false) }
    val localView = LocalView.current
    fun focusTag(): String = localView.findFocus()?.let { it.javaClass.simpleName } ?: "null"
    // 本次沉浸隐藏退场前, 焦点是否在顶部条(胶囊或弹幕按钮)上。true 才在退场段禁用背景卡片、
    // 挡焦点重搜提前点亮; false(本来就在卡片上)则保持卡片持焦, 不摘焦、不缩回。
    var retireFromBar by remember { mutableStateOf(false) }
    // 沉浸隐藏那一刻焦点还停在顶部按钮: 不立刻把焦点钉回直播卡, 等顶部条淡出到透明后再转焦,
    // 避免按钮还在隐、卡片已经先点亮。
    var pendingReturnLive by remember { mutableStateOf(false) }
    var lastFocusedIndex by remember { mutableStateOf(0) }
    // 浮层打开那一刻快照下原来停留的卡片: 浮层期间 focusedKey/lastFocusedIndex 可能被其它
    // 焦点效果改写, 关闭时以这份快照为准, 避免回落到首卡。
    var savedOverlayKey by remember { mutableStateOf<String?>(null) }
    var savedOverlayIndex by remember { mutableStateOf(0) }
    // 打开浮层前焦点是否真的在某张卡片上(而不是右上角的控制中心按钮): 从按钮打开控制中心时,
    // 不该让"上一次停留的卡片"突然亮起来。
    var overlayFromCard by remember { mutableStateOf(false) }
    // 本次控制中心是从直播菜单里那颗胶囊(控制中心按钮)打开的。那一刻焦点在按钮上, 不在任何
    // 卡片上, 但 focusedKey 还留着进菜单前停留的直播卡 —— 只按 focusedKey 判断"从卡片打开"的话,
    // 面板一出来那张卡就按选中尺寸亮起来(看着"打开控制中心瞬间卡片变大"), 关面板焦点也回它。
    // 所以这一路单独标出来: 面板期间、以及退回直播菜单那一帧, 都不许点亮卡片。
    var ccFromMenu by remember { mutableStateOf(false) }
    // 个性化面板是不是还"垫在"当前浮层下面。密码框这一层会把 lastOverlay 写成 Pin,
    // 所以单独记一份: 只有面板真的被换成别的浮层时才算关掉。
    var sheetBehind by remember { mutableStateOf(false) }
    // 本次浮层(密码框/儿童模式)是不是垫在个性化面板下面: 关闭后焦点由面板自己还给里面那颗
    // 按钮, 主界面既不回背景卡片, 也不回右上角胶囊。
    var backingSheet by remember { mutableStateOf(false) }
    // 浮层打开到"焦点确认落回某处"为止: 这段时间里原卡片继续按选中画、缩放跳变不演过渡,
    // 网格里也只让它可聚焦(见 restoreHold) —— 面板节点撤掉的那一帧, Compose 重新搜焦点时
    // 唯一的目标就是它, 不会先点亮首卡。
    var restoringFocus by remember { mutableStateOf(false) }
    // 浮层刚关掉的那 260ms 仍然算"过渡期": 恢复效果跑完到 focusedKey 稳定之间可能还差一两帧,
    // 这一段里如果 snapScale 已经撤掉, 卡片就会按弹簧缩一下再弹回来 —— 用户看到的就是
    // "二级菜单关闭时焦点卡片短暂缩小"。留着这段静置, 任何迟到的状态变化都直接跳到位。
    var overlaySettling by remember { mutableStateOf(false) }
    // 组合第一次进入时记下是不是冷启动: 冷启动才让首卡自己抢焦点, 热启动保留原焦点。
    val coldStart = remember { !BootVeil.desktopShown }
    val columns = AerialSettings.homeColumns
    // 用derivedStateOf避免每次重组都遍历apps列表
    val focusedIndex by remember(apps, focusedKey) {
        derivedStateOf { apps.indexOfFirst { it.key == focusedKey } }
    }
    val focusedRow by remember(apps, focusedKey, pillFocused, columns) {
        derivedStateOf {
            if (pillFocused || focusedIndex < 0) 0 else focusedIndex / columns
        }
    }
    val focusedPkg by remember(apps, focusedIndex) {
        derivedStateOf { apps.getOrNull(focusedIndex)?.packageName ?: "" }
    }
    // Kids mode's lock covers Home: nothing under it takes focus.
    val kidsLock = if (Restricted.active) Restricted.lock else null
    // 家长电视锁定: 与儿童锁屏独立, 但同样把桌面拦下, 遮罩压在所有 UI 之上。
    val tvLocked = TvLock.locked
    val homeBlocked = kidsLock != null || tvLocked
    // 浮层关掉的这一两帧: 网格里只让"要回去的那张卡"可聚焦。Compose 在面板节点被移除的同
    // 一帧会重新做一次焦点搜索, 落到第一个可聚焦节点(0 号卡)并当场画成选中; 我们事后请求
    // 至少要晚一帧(本机一帧 61–84ms), 那一帧已经画出去了。把其它卡片按住, 焦点搜索就只剩
    // 一个目标, 零延迟、也不用再补请求。
    val restoreHold = overlay == Overlay.None && restoringFocus && !homeBlocked
    // 当前停留卡本身属于直播预览: 归还就回这张 —— 第一排并排多个直播预览应用时, 不再总落第一个;
    // 当前不是直播卡(焦点已被浮层/按钮接管)时回退到第一个直播包。
    val currentLiveIdx = if (focusedIndex in apps.indices &&
        apps[focusedIndex].packageName in AerialSettings.liveAppPackages) focusedIndex else -1
    // 直播预览载体卡(网格里第一张属于 liveAppPackages 的卡): 直播二级菜单关闭后的固定归还目标,
    // 不绕 stale focusedKey/focusedIndex 推导, 避免恢复窗口放不出可聚焦卡、焦点被兜底拽回胶囊。
    val liveCardIdx = if (currentLiveIdx >= 0) currentLiveIdx else
        apps.indexOfFirst { it.packageName in AerialSettings.liveAppPackages }
    // 恢复窗口里唯一可聚焦的卡片: 从卡片上打开的浮层回这张; 从右上角按钮打开的浮层回按钮,
    // 这时一张卡片都不放出来, 焦点搜索就只能落到按钮上。
    // 例外: 从顶部胶囊/弹幕进直播二级菜单(overlayFromCard=false)时, 归还目标仍是直播载体卡,
    // 直接锁定载体卡 index, 不依赖 focusedKey 是否过期。
    val restoreKey = when {
        overlayFromCard -> savedOverlayKey
        liveCardIdx >= 0 -> apps[liveCardIdx].key
        focusedPkg in AerialSettings.liveAppPackages -> apps.getOrNull(focusedIndex)?.key
        else -> null
    }
    val gridEnabled = overlay == Overlay.None && !homeBlocked && !restoreHold

// ===== 直播预览和UI隐藏状态 =====
    // liveReady/liveStatusTick 用 State 持有者暴露，而不是 by 委托：
    // 主 composable 不在 composition 阶段读它们的值，避免直播就绪/状态轮询
    // 这两个仅驱动 LaunchedEffect 的状态变化触发整棵 HomeScreen 树重组（低端盒子上明显卡顿）。
    
    val liveReadyState = remember { mutableStateOf(false) }
    var liveLoadingState = remember { mutableStateOf(false) }
    // 全灭待机壁纸态: 预览位退回壁纸、不起流; 轮询到开播源后由预览侧自动唤醒复位。
    val liveIdleState = remember { mutableStateOf(false) }
    var liveMenuOpen by remember { mutableStateOf(false) }
    // 二级菜单是否已完全退场隐藏: 关闭菜单后焦点归还卡片要等这一刻, 不在淡出中途抢焦点。
    var liveMenuHidden by remember { mutableStateOf(true) }
    // 弹幕设置浮层是否开着: 开着期间二级菜单不定时自动收起。
    var dmPanelOpen by remember { mutableStateOf(false) }
    // 发弹幕弹窗是否开着: 同样不定时关闭二级菜单。
    var dmSendOpen by remember { mutableStateOf(false) }
    // 分组选择三角窗是否开着: 与弹幕设置浮层同级, 开着期间不定时自动沉浸/收起。
    var switchMenuOpen by remember { mutableStateOf(false) }
    var liveMoving by remember { mutableStateOf(false) }
    // ccFromLiveMenu 已移到 ViewModel
    val liveStatusTickState = remember { mutableStateOf(0) }
    var lastKeyTime by remember { mutableStateOf(0L) }
    // 焦点从普通卡移到直播卡时, 卡片缩放动画还在跑; 从直播卡移走时, 也不能让画面在卡片缩回
    // 去的途中就消失 —— 所以收尾统一等一个动画时长。儿童/长辈模式同样按开播情况起流:
    // 有开播源就起流预览, 全灭待机才由预览侧退回壁纸, 不在此按模式一刀切停流。
    val previewWanted = AerialSettings.livePreviewEnabled &&
        focusedPkg in AerialSettings.liveAppPackages &&
        focusedRow == 0 &&
        !vm.screensaverVisible && moving == null
    var previewHold by remember { mutableStateOf(previewWanted) }
    // 按下键离开直播卡是"明确的下一步", 不必等动画: 置一次标记, 让下面这次收尾直接生效。
    var previewLeaveNow by remember { mutableStateOf(false) }
    // 进沉浸隐藏(BACK)的时间戳, 供首帧打点算状态翻转到重组生效的延迟, 定位退场动画被卡顿积压的那一段。
    var backHideAt by remember { mutableStateOf(0L) }
    LaunchedEffect(previewWanted) {
        if (previewWanted) {
            previewHold = true
            previewLeaveNow = false
        } else if (previewLeaveNow) {
            previewLeaveNow = false
            previewHold = false
        } else {
            kotlinx.coroutines.delay(PREVIEW_EXIT_MS)
            previewHold = false
        }
    }
    // 受限/锁定态整屏被遮罩拦下: 预览层一并强制收起并释放播放器, 不依赖焦点迁移成功——
    // 进锁瞬间背景卡片 canFocus 已置 false, 迁焦点的 requestFocus 会被焦点系统拒绝,
    // 焦点残留旧直播卡会让预览按"焦点在直播卡"继续出流。口径与下方退直播 effect 一致:
    // 儿童/长辈模式激活或电视锁定, 不只看限时锁 kidsLock(未到休息时间时 lock 为 null)。
    val lockedDown = Restricted.active || tvLocked
    val channelPreviewVisible = (previewWanted || previewHold) && !lockedDown
    val uiAlpha by androidx.compose.animation.core.animateFloatAsState(
        targetValue = when {
            overlay is Overlay.LiveSourceMenu || overlay is Overlay.ControlCenter || overlay is Overlay.Wallpaper ||
                overlay is Overlay.Pin || overlay is Overlay.Kids -> 0f
            channelPreviewVisible && vm.uiHidden -> 0f
            else -> 1f
        },
        animationSpec = androidx.compose.animation.core.tween(UI_FADE_MS, easing = Motion.EaseInOut), label = "uiAlpha")
    // 一级菜单弹幕三按钮: 与控制中心胶囊同属一级焦点体系, 排在胶囊左侧; 浮层/弹窗随此组件。
    // 胶囊显隐(沉浸隐藏)走淡入淡出, 与弹幕按钮动画节奏对齐, 不再一闪即现。
    // 焦点一旦离开第一排(下到第二排及以下), 右上角控制中心胶囊就淡出收起:
    // 往下翻的时候它压在卡片区上方很碍眼, 和弹幕三按钮(只在 focusedRow == 0 时露出)取同一个口径。
    // 焦点回到第一排 / 落在胶囊自己身上(pillFocused 时 focusedRow 恒 0) / 焦点不在任何卡上(focusedIndex<0
    // 也当 0), 都会重新淡入, 不会出现"胶囊隐了但焦点还挂在它身上"的状态。
    // 卡片布局单排时"第一排之外"就该收(单排时第二排已经是翻页后的内容);
    // 双排时屏幕上本来就有两排, 焦点停在第二排还压在卡片区里不算越界, 从第三排起才收。
    // 口径按用户给的: 双排 -> 第三排开始隐藏; 单排 -> 第二排开始隐藏。
    val pillRowLimit = if (AerialSettings.oneRowHome) 1 else 2
    // 卡片上下文菜单 / 文件夹: 从卡片上打开的二级小菜单, 背后顶部条仍按菜单前的状态保留可见
    // (控制中心胶囊本来就没隐), 弹幕组 / 壁纸声音不再被 overlay 布尔一并藏掉; 只是不可聚焦。
    val cardMenuOpen = overlay is Overlay.AppMenu || overlay is Overlay.Folder
    val pillVisible = !homeBlocked && focusedRow < pillRowLimit &&
        !(channelPreviewVisible && vm.uiHidden && focusedPkg in AerialSettings.liveAppPackages)
    val homeDmSource = remember(vm.liveSources, vm.followSources, vm.pendingLiveSourceId, vm.currentLiveSourceId) {
        vm.resolveSource(vm.pendingLiveSourceId ?: vm.currentLiveSourceId)
    }
    // 壁纸声音按钮: 仅纯壁纸桌面显示; 屏保、直播预览(聚焦直播卡起流全程)、任一浮层(个性化及其子页)
    // 一律隐藏。显隐口径与控制中心胶囊(pillVisible)对齐: 翻到第二排/沉浸隐藏/预览压盖时两者一起淡出。
    val wallpaperSoundVisible = !homeBlocked && (overlay == Overlay.None || cardMenuOpen) && !vm.screensaverVisible && !channelPreviewVisible && Wallpapers.moves() && pillVisible
    val dmVisible = !homeBlocked && (overlay == Overlay.None || cardMenuOpen) && channelPreviewVisible &&
        focusedPkg in AerialSettings.liveAppPackages && focusedRow == 0 && !vm.uiHidden
    // 顶部条首个焦点: 按可见性取最左按钮 —— B站直播卡落最左弹幕开关; 纯壁纸态落壁纸声音胶囊;
    // 其余(非B站/浮层/沉浸隐藏)兜底控制中心胶囊。任何场景首次/归还到顶部条都不直接落最右胶囊。
    val dmToggleFocusable = dmVisible && homeDmSource?.isBilibiliStream == true
    val topBarReq: FocusRequester = when {
        dmToggleFocusable -> dmToggleReq
        wallpaperSoundVisible -> wallpaperSoundReq
        else -> pillRequester
    }
    // 渐显渐隐四方向对齐: 开/关同一条 EaseInOut 对称曲线, 时长给足, 不再 EaseOut 前冲导致
    // 打开一帧跳变、淡入看不出; 弹幕三按钮与控制中心胶囊都吃这一条 barAlpha 节奏。
    val pillAlpha by androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (pillVisible) 1f else 0f,
        animationSpec = androidx.compose.animation.core.tween(220, easing = Motion.EaseInOut),
        label = "pillAlpha",
    )
    // 一级正在沉浸隐藏(顶部条淡出段): 弹幕按钮保留持焦, 不在淡出中途先失焦褪白底。
    val homeRetiring = vm.uiHidden && overlay == Overlay.None
    LaunchedEffect(channelPreviewVisible) {
        vm.livePlaying = channelPreviewVisible
        liveReadyState.value = false
        // 预览收起时外层加载态一并复位: 双保险, 防止预览组件回调没送达导致胶囊残留在屏上。
        if (!channelPreviewVisible) liveLoadingState.value = false
    }

    // 把一级菜单当前焦点停留的直播预览卡 id 同步给 ViewModel, 供手机端判断"正在看哪一路"。
    // 兜底: 焦点被播放器/浮层短暂接管、但预览仍在出流时, 回退当前正在播的这一路; 浮层打开也
    // 保留这一路, 避免手机端在看蓝标跟着焦点一起掉成绿标(关闭浮层后再随焦点更新)。
    LaunchedEffect(focusedKey, overlay, vm.livePlaying, vm.currentLiveSourceId) {
        var liveId = focusedKey?.takeIf { it.startsWith(LIVE_KEY_PREFIX) }?.removePrefix(LIVE_KEY_PREFIX) ?: ""
        if (liveId.isEmpty() && vm.livePlaying) liveId = vm.currentLiveSourceId
        vm.setFocusedLiveId(liveId)
        // 同步主屏焦点应用卡: 焦点停留哪张应用/源/文件夹就记哪张; 焦点离开卡片(到胶囊/控制中心)则清空。
        vm.setFocusedAppKey(focusedKey ?: "")
        // 焦点落到新卡(手动切台)即退出待机壁纸态, 下一轮若仍全灭会重新进入。
        if (focusedKey != null) liveIdleState.value = false
        DiagLog.i("直播在看调试: focused=$focusedKey focusLive=${vm.focusedLiveId} current=${vm.currentLiveSourceId} playing=${vm.livePlaying} overlay=$overlay")
    }

    // 揭罩轮询: 不管网格里有没有标记的直播预览卡, 都按普通节奏撤——数据加载完、首卡真的拿到
    // 焦点后才撤。直播预览在桌面里自行加载(浮层提示), 不再用遮罩等它出帧(这台盒子上预挂载
    // 会抢解码器/盖住壁纸, 已证伪)。每 150ms 读一次现场 State; 遮罩重挂时 generation 变了重启。
    LaunchedEffect(BootVeil.generation) {
        val start = System.currentTimeMillis()
        while (!BootVeil.hasArmed()) {
            BootVeil.revealContent()
            // 循环里直接读 vm.apps: 不能用组合阶段抓下来的局部 apps 引用,
            // 那是最初的空 List, vm.apps 更新后协程里看不到新列表(n 永远是 0)。
            val grid = vm.apps
            val ready = liveReadyState.value
            val elapsed = System.currentTimeMillis() - start
            // 首排真的拿到焦点了(卡片节点已上屏)才撤; 否则撤开遮罩先露出的是一张壁纸,
            // 卡片要再晚一下才画出来 —— "冷启动最开始是壁纸"就是这么来的。
            // 这台盒子(DBBOX-A2)实测 setContent 后约 8.8s 才落首卡焦点, 之前 3s 的兜底必然
            // 早于首卡, 这就是"有概率在落首卡之前就撤下"的来源: 兜底必须长于落焦时间,
            // 又不能顶到 MainActivity 的 forceFinish(冷启动 13s), 故取 9.5s。
            val cardsOnScreen = focusedKey != null
            val steady = cardsOnScreen || elapsed > BOOT_STEADY_FALLBACK_MS
            when {
                // 预览已经出帧: 提前一点撤。
                ready -> BootVeil.arm(300)
                // 普通分支: 加载完、首卡落焦后撤(有直播卡也是这个节奏)。
                vm.loaded && grid.isNotEmpty() && elapsed > 1000 && steady -> {
                    DiagLog.i("启动调试: 遮罩待命于 +${elapsed}ms 焦点=${focusedKey ?: "无"}")
                    BootVeil.arm(500)
                }
            }
            if (BootVeil.hasArmed()) break
            delay(150)
        }
    }

    // 焦点在IPTV卡片时立即检测一次直播状态, 然后每30秒刷新; 其他场景刷新后重置计时
    // 抽到独立 composable 里读 liveStatusTickState，tick 变化只重组这个小节点，不带动整棵树。
    LiveStatusPollingEffect(channelPreviewVisible, liveStatusTickState, vm)
    // 网络恢复事件: 离线回到在线时立即补刷一轮直播状态, 不必干等下一个 30s 轮询。
    // 复用 vm.network(由 MainActivity 的 ConnectivityManager 回调回写), 不另注册系统回调。
    var prevOffline by remember { mutableStateOf(vm.network.kind == NetKind.Offline) }
    LaunchedEffect(vm.network.kind) {
        val offline = vm.network.kind == NetKind.Offline
        if (prevOffline && !offline && channelPreviewVisible) {
            DiagLog.i("直播状态: 网络恢复, 立即刷新一轮")
            vm.checkLiveStatuses()
            liveStatusTickState.value++
        }
        prevOffline = offline
    }
    // 直播预览开关被关闭时: 若正停在直播源菜单, 立即关闭菜单回到一级应用网格(应用菜单)。
    // 口径: 仅判开关, "无预览应用"不触发电视端回退。
    LaunchedEffect(AerialSettings.livePreviewEnabled) {
        if (!AerialSettings.livePreviewEnabled && overlay is Overlay.LiveSourceMenu) {
            vm.overlay = Overlay.None
        }
    }
    // 二级菜单打开时如果有未知状态的源, 也触发一次检测
    LaunchedEffect(overlay is Overlay.LiveSourceMenu) {
        if (overlay is Overlay.LiveSourceMenu) {
            liveMenuHidden = false
            val unknown = vm.getAllLiveSources().any { it.liveStatus == 0 }
            if (unknown) {
                DiagLog.i("直播状态: 直播菜单已打开, 刷新未轮询的源")
                vm.checkLiveStatuses()
                liveStatusTickState.value++
            }
        }
    }
    // 10秒无操作自动隐藏UI（直播加载成功后才开始计时）
    // 抽到独立 composable 里读 liveReadyState，就绪 false→true 只重组这个小节点，不带动整棵树。
    LiveUiAutoHideEffect(
        focusedPkg = focusedPkg,
        overlay = overlay,
        uiHidden = vm.uiHidden,
        onUiHiddenChange = { vm.uiHidden = it },
        lastKeyTime = lastKeyTime,
        channelPreviewVisible = channelPreviewVisible,
        liveMenuOpen = liveMenuOpen,
        dmPanelOpen = dmPanelOpen,
        dmSendOpen = dmSendOpen,
        switchMenuOpen = switchMenuOpen,
        liveMoving = liveMoving,
        liveReadyState = liveReadyState,
        vm = vm,
    )
    // HOME键（onHomePressed）被按下时恢复UI显示
    LaunchedEffect(vm.homePressCount) {
        if (vm.homePressCount > 0 && vm.uiHidden) vm.uiHidden = false
    }
    // The aerial wallpaper's film, and how far it shows through.
    val filmCover = remember { Animatable(0f) }
    val liveFilm = remember { LiveFilm() }
    DisposableEffect(liveFilm) {
        LiveFilm.onHome = liveFilm
        onDispose { if (LiveFilm.onHome === liveFilm) LiveFilm.onHome = null }
    }
    // A screensaver of aerials over the aerial wallpaper carries the wallpaper's film on, one shot
    // from Home to screensaver: the apps fade, the clock moves to the corner. Whether the film is
    // moving already or still on its frame (Back on the top row), as long as Home shows it: on the
    // top row with nothing over it. A film that does not move within FILM_SAVER_WAIT_MS hands over
    // to the screensaver's own films.
    var filmFailed by remember(vm.screensaverVisible) { mutableStateOf(false) }
    val homeVideo = remember { HomeVideo() }
    val filmSaverChosen = remember(vm.screensaverVisible) {
        vm.screensaverVisible && Wallpapers.selectedId == Wallpapers.LIVE && Wallpapers.screensaver == ScreensaverMode.Aerial &&
            AerialFormats.screensaverCarriesWallpaper(appContext) &&
            (filmCover.value > 0.5f || focusedRow == 0 && overlay == Overlay.None && moving == null)
    }
    val filmSaver = filmSaverChosen && !filmFailed
    LaunchedEffect(filmSaverChosen) {
        if (!filmSaverChosen) return@LaunchedEffect
        val moved = withTimeoutOrNull(FILM_SAVER_WAIT_MS) { snapshotFlow { filmCover.value > 0.99f }.first { it } }
        if (moved == null) {
            DiagLog.i("壁纸影片未切到屏保; 改用屏保自带影片")
            filmFailed = true
        }
    }
    // The plate over a stopped film, once its glass is ready; out as the film moves again.
    val filmStopped by animateFloatAsState(
        if (liveFilm.stopped) 1f else 0f,
        tween(if (liveFilm.stopped) 250 else 900, easing = Motion.EaseOut), label = "film-stopped",
    )
    // A photo screensaver over a picture wallpaper carries the picture on the same way: its shading
    // lifts and it slowly draws in from just as Home shows it (HomeBackground), and the photos move
    // on from it.
    val stillSaver = remember(vm.screensaverVisible) {
        if (vm.screensaverVisible && focusedRow == 0 && overlay == Overlay.None && moving == null && Wallpapers.backdrop != null) {
            Wallpapers.screensaverPicture()
        } else null
    }
    val stillCarry = remember(stillSaver) { stillSaver?.let { SaverCarry.Still(it) } }
    // 二创: 视频壁纸进视频屏保时, 不另起一个播放器(那样会黑一下、卡一下),
    // 直接让 Home 的影片接着播, 只把一级菜单淡出——和直播菜单打开时一个思路。
    var videoFailed by remember(vm.screensaverVisible) { mutableStateOf(false) }
    val videoCarry = remember(vm.screensaverVisible) {
        vm.screensaverVisible && Wallpapers.isVideo() && Wallpapers.screensaver == ScreensaverMode.Videos &&
            focusedRow == 0 && overlay == Overlay.None && moving == null
    }
    val videoSaver = videoCarry && !videoFailed
    LaunchedEffect(videoCarry) {
        if (!videoCarry) return@LaunchedEffect
        // 影片没能接上(解码失败之类): 退回屏保自己的播放器, 别让屏幕空着
        val shown = withTimeoutOrNull(FILM_SAVER_WAIT_MS) { snapshotFlow { filmCover.value > 0.99f }.first { it } }
        if (shown == null) {
            DiagLog.i("视频壁纸未能续播给屏保; 改用屏保自带影片")
            videoFailed = true
        }
    }
    var saverImage by remember { mutableStateOf<ImageBitmap?>(null) }
    val saverReveal = remember { Animatable(0f) }
    val saverPush = remember { Animatable(0f) }
    LaunchedEffect(stillSaver) {
        if (stillSaver != null) {
            saverPush.snapTo(0f)
            saverImage = withContext(Dispatchers.Default) {
                Wallpapers.picture(stillSaver, Wallpapers.screenW, Wallpapers.screenH)?.asImageBitmap()
            } ?: return@LaunchedEffect
            coroutineScope {
                val pushing = if (reduced) null else launch { drawIn(saverPush) }
                launch { saverReveal.animateTo(1f, tween(1800, easing = Motion.EaseInOut)) }
                // Covered by the next photo: nothing of it shows, so it stops drawing.
                snapshotFlow { stillCarry?.covered == true }.first { it }
                pushing?.cancel()
                saverReveal.snapTo(0f)
                saverPush.snapTo(0f)
            }
        } else if (saverImage != null) {
            // Back to Home: the picture settles back as the shading returns.
            coroutineScope {
                launch { saverPush.animateTo(0f, tween(380, easing = Motion.EaseOut)) }
                saverReveal.animateTo(0f, tween(380, easing = Motion.EaseOut))
            }
            saverImage = null
        }
    }
    val carrying = filmSaver || stillSaver != null || videoSaver
    val toSaver = remember { Animatable(0f) }
    LaunchedEffect(carrying) {
        when {
            reduced -> toSaver.snapTo(if (carrying) 1f else 0f)
            carrying -> toSaver.animateTo(1f, tween(SAVER_FADE_MS, easing = Motion.EaseInOut))
            // A key woke it: Home comes back at once and settles in, the way it went. At 380 ms the
            // apps' part of it (60% of the way) was over in a blink and read as a cut (issue #357).
            else -> toSaver.animateTo(0f, tween(SAVER_FADE_MS, easing = Motion.EaseInOut))
        }
    }
    // The large clock's time goes back the way it came, at half the pace. On Home's 650 ms ease-out
    // it was most of the way back in two or three frames (Xiaomi MiTV-MFTR0: 45-57 ms a frame as it
    // wakes) and leapt; out of the corner and back are one motion run both ways.
    val clockToSaver = remember { Animatable(0f) }
    LaunchedEffect(carrying) {
        when {
            reduced -> clockToSaver.snapTo(if (carrying) 1f else 0f)
            carrying -> clockToSaver.animateTo(1f, tween(SAVER_FADE_MS, easing = Motion.EaseInOut))
            else -> clockToSaver.animateTo(0f, tween(SAVER_FADE_MS, easing = Motion.EaseInOut))
        }
    }

    /**
     * 屏保过渡那一整套动效的驱动值: 进屏保时是 [toSaver], 打开一级/二级菜单、隐藏 UI 时
     * 借用同一个值(1 - uiAlpha)。这样菜单的显隐不是单纯的透明度: 卡片逐列错峰淡出、
     * 往下沉一点、底板和时钟一起退场, 和"视频壁纸↔屏保"是同一套动作、同样 0.5 秒。
     */
    val overlayAmt = 1f - uiAlpha
    val saverLike = maxOf(toSaver.value, overlayAmt)

    // Grid scroll offset (px). The remote sets it from the focused row; a finger drags it freely
    // (issue #60), and then it stays where the finger left it until the next key press.
    val scroll = remember { Animatable(0f) }
    var dragged by remember { mutableStateOf(false) }
    val movingNow by rememberUpdatedState(moving)

    fun focusApp(index: Int) {
        val app = apps.getOrNull(index.coerceIn(0, (apps.size - 1).coerceAtLeast(0))) ?: return
        runCatching { requester(app.key).requestFocus() }
    }

    // 选中一路直播(手机端点「在电视端观看」或电视端菜单点选): 直播源本身不在桌面网格里,
    // 挂起待开播时先把焦点落到第一张「直播预览载体」应用卡上, 让预览层激活并起流这一路;
    // 等浮层关闭的恢复焦点跑完后再落焦, 避免被拉回旧停留卡。没有载体卡就不抢焦点。
    LaunchedEffect(vm.pendingLiveSourceId) {
        val pending = vm.pendingLiveSourceId ?: return@LaunchedEffect
        // 锁屏期间桌面网格被遮罩盖住、不可交互: 不把焦点拽到载体卡, 留给锁屏按钮。
        if (kidsLock != null) return@LaunchedEffect
        val idx = apps.indexOfFirst { it.packageName in AerialSettings.liveAppPackages }
        // 远程观看打断"浮层关闭后回原卡"的恢复窗口: 人可能正停在文件夹/菜单里,
        // 恢复流程会把焦点拉回来源卡、网格按住不放, 载体卡抢不到焦点、预览层不激活起流。
        restoringFocus = false
        focusAfterOverlay = null
        savedOverlayKey = null
        savedOverlayIndex = 0
        overlayFromCard = false
        DiagLog.i("观看选源: 落焦点到载体卡 idx=$idx pending=$pending")
        if (idx < 0) return@LaunchedEffect
        withFrameNanos { }
        withFrameNanos { }
        var tries = 0
        while (tries < 5) {
            focusApp(idx)
            if (focusedKey == apps[idx].key) break
            withFrameNanos { }
            tries++
        }
    }

    // 手机端「离开直播」: 焦点从直播预览卡迁到左右相邻普通应用卡; 同排无相邻再落下方卡。
    LaunchedEffect(vm.leaveLiveFocusTick) {
        if (vm.leaveLiveFocusTick == 0) return@LaunchedEffect
        val base = currentLiveIdx.takeIf { it >= 0 } ?: liveCardIdx
        if (base < 0) { DiagLog.i("退出直播: 无直播载体卡, 未迁焦点"); return@LaunchedEffect }
        val row = base / columns
        val left = (base - 1).takeIf { it >= 0 && it / columns == row }
        val right = (base + 1).takeIf { it < apps.size && it / columns == row }
        val down = (base + columns).takeIf { it < apps.size }
        val target = listOfNotNull(left, right, down)
            .filter { apps[it].packageName !in AerialSettings.liveAppPackages }
            .firstOrNull()
        if (target == null) { DiagLog.i("退出直播: 无非直播相邻卡可落, 未迁焦点 base=$base"); return@LaunchedEffect }
        focusApp(target)
        DiagLog.i("退出直播: base=$base target=$target key=${apps[target].key} focused=${focusedKey ?: "无"}")
    }

    // 记住上一个浮层: 从二级菜单回到一级时要用它判断焦点落点; 进入浮层的那一刻快照下原卡片。
    // 快照不能在 overlay 回 None 的同帧清掉 —— 恢复效果也在这一帧跑, 先清就读不到了;
    // 等恢复效果用完再清。
    LaunchedEffect(overlay) {
        if (overlay == Overlay.None) {
            if (overlaySettling) {
                kotlinx.coroutines.delay(260)
                overlaySettling = false
            }
        } else {
            overlaySettling = true
        }
        if (overlay is Overlay.Pin || overlay is Overlay.Kids) {
            // 密码框、儿童/长辈模式设置都是临时层: 面板要不要留在下面, 按它们出现之前的状态算。
        } else {
            sheetBehind = overlay is Overlay.Wallpaper
        }
        if (overlay != Overlay.None) {
            lastOverlay = overlay
            if (overlay is Overlay.ControlCenter) ccFromMenu = vm.ccFromLiveMenu
            // 每次都重新快照, 不能拿"是不是 null"当门槛: 上一次浮层的收尾要是没跑到
            // (面板关掉时是直接回控制中心、overlay 没经过 None, 收尾效果根本不跑),
            // 旧快照会一直留在这儿。那时候从控制中心按钮打开控制中心, 也会把"上一次停留的
            // 那张卡"当成是从卡片打开的: 一开面板它就按选中尺寸亮起来(看着"变大了"),
            // 关面板焦点也回它而不是回按钮 —— 正是这次报的现象。
            savedOverlayKey = focusedKey
            savedOverlayIndex = lastFocusedIndex
            backingSheet = sheetBehind && (overlay is Overlay.Pin || overlay is Overlay.Kids)
            // 从直播菜单那颗胶囊进来的不算"从卡片": 焦点明明在按钮上(focusedKey 只是旧值)。
            // 注意: 这里只决定关闭浮层后的落点(回卡片还是回胶囊), 盖住期间卡片是否点亮
            // 由预选判定单独控制; 不能把"经控制中心退回菜单"也排除掉, 否则关菜单会误回胶囊。
            overlayFromCard = focusedKey != null && !pillFocused &&
                !(overlay is Overlay.ControlCenter && ccFromMenu) &&
                // 密码框/儿童模式盖在个性化面板上时, 关闭后由面板自己把焦点还给里面那颗按钮,
                // 不按背景卡片快照回主界面卡片(实测会落到天气这类背景卡上)。
                !sheetBehind
            DiagLog.i(
                "控制中心调试: 浮层打开 $overlay 快照 key=$savedOverlayKey pill=$pillFocused " +
                    "从卡片=$overlayFromCard 菜单胶囊=$ccFromMenu",
            )
            // 从这一刻起进入"恢复窗口": 关掉浮层时网格只放目标卡可聚焦, 首卡抢不到焦点。
            restoringFocus = true
        } else {
            ccFromMenu = false
        }
    }

    // 浮层关闭时把焦点放回原处。这里不再做"事后补救": 面板关闭时 Compose 会把焦点重新搜
    // 一遍落到第一个可聚焦节点(0 号卡), 并当场画成选中; 我们的请求至少要晚一帧(本机一帧
    // 61–84ms), 那一帧已经画出去了(日志: 30.564 面板失焦 / 30.565 首卡拿到焦点 /
    // 30.649 恢复效果才跑)。所以改成在浮层打开时就按住其它卡片, 关闭那一帧焦点搜索只有
    // 一个目标, 天然落回原卡片; 这里只做确认和兜底。
    LaunchedEffect(vm.loaded, overlay) {
        if (overlay != Overlay.None) return@LaunchedEffect
        if (!restoringFocus) return@LaunchedEffect
        // 刚关闭的是二级菜单: 等它退场动画完全结束(liveMenuHidden)再归还焦点, 不在淡出中途把焦点跳回卡片、
        // 卡片先于菜单隐藏亮起来。带超时兜底: 回调万一没到, 也不能把焦点归还永久卡死。
        if (lastOverlay is Overlay.LiveSourceMenu && !liveMenuHidden) {
            withTimeoutOrNull(1000) { snapshotFlow { liveMenuHidden }.first { it } }
        }
        if (!vm.loaded) {
            // 数据还没读出来就没法落点: 先放开, 别让网格一直按着。
            restoringFocus = false
            savedOverlayKey = null
            savedOverlayIndex = 0
            overlayFromCard = false
            backingSheet = false
            return@LaunchedEffect
        }
        // 守卫: 焦点已落在直播预览载体卡上时, 浮层关闭不要再把焦点拉回普通应用卡,
        // 避免远程切流后焦点被拽走、手机端跟着跳回应用菜单首页。
        // 例外只针对控制中心: 从右上角胶囊打开控制中心的, 关闭后回胶囊。二级菜单即便入口
        // 在胶囊, 关闭也必须回直播载体卡 —— 不能套控制中心那条例外, 否则落不到卡上、被兜底拽回胶囊。
        val fromControlCenterPill = pillFocused && lastOverlay !is Overlay.LiveSourceMenu
        val onLivePreview = focusedPkg in AerialSettings.liveAppPackages && focusedRow == 0 && !fromControlCenterPill
        if (onLivePreview) {
            // 浮层刚关闭那一帧焦点可能还挂在浮层残留项上, 不能凭残留 focusedKey 直接放手:
            // 焦点重搜的空档会被右上角首页胶囊抢走(#718)。先解除恢复按住窗口, 再补帧把
            // 焦点显式钉回直播载体卡, 与「观看选源落焦载体卡」同一套请求方式。
            val liveIdx = liveCardIdx
            restoringFocus = false
            savedOverlayKey = null
            savedOverlayIndex = 0
            overlayFromCard = false
            backingSheet = false
            if (liveIdx >= 0) {
                // 不拿 stale focusedKey 当成功判据: 旧值可能就是这张卡的 key, 第一帧误判提前退出,
                // 请求被吞也没人重试。固定跑满帧数逐帧请求, 让焦点树在后续帧稳定落到载体卡。
                var tries = 0
                while (tries < 5) {
                    focusApp(liveIdx)
                    withFrameNanos { }
                    tries++
                }
            }
            DiagLog.i("控制中心调试: 钉回直播载体卡 idx=$liveIdx focused=$focusedKey " +
                "restoreKey=$restoreKey focusedIndex=$focusedIndex focusedPkg=$focusedPkg " +
                "restoreHold=$restoreHold overlayFromCard=$overlayFromCard lastOverlay=$lastOverlay")
            return@LaunchedEffect
        }
        val wanted = focusAfterOverlay
        focusAfterOverlay = null
        // 落点: 文件夹/卡片菜单自己指定过就听它的; 从卡片上打开的浮层回原卡片;
        // 从右上角控制中心按钮打开的, 回按钮(不点亮上次停留的卡片)。
        val targetKey = when {
            wanted != null -> wanted
            overlayFromCard -> savedOverlayKey
            else -> null
        }
        var targetIndex = if (targetKey == null) -1 else apps.indexOfFirst { it.key == targetKey }
        // 快照那张卡没了(被隐藏/卸载): 退到上次停留的位置, 也别落回首卡。
        if (targetIndex < 0 && overlayFromCard && apps.isNotEmpty()) {
            targetIndex = lastFocusedIndex.coerceIn(0, apps.size - 1)
        }
        DiagLog.i(
            "控制中心调试: 浮层关闭, 恢复目标=$targetKey idx=$targetIndex " +
                "focused=$focusedKey saved=$savedOverlayKey pill=$pillFocused lastOverlay=$lastOverlay",
        )
        if (targetIndex >= 0) {
            val key = apps[targetIndex].key
            // 一般第 0 次就成立: 面板撤掉那一帧焦点搜索已经落到它了, 这里只是确认;
            // 节点还没使能/请求被吞时再补两帧。
            var tries = 0
            while (tries < 3) {
                // 每轮都请求一次: 已经拿到焦点时是一次空操作, 而 focusedKey 可能是浮层打开
                // 之前留下的旧值, 不能只靠它判断"真的落位了"。
                focusApp(targetIndex)
                if (focusedKey == key) break
                withFrameNanos { }
                tries++
            }
        } else if (!backingSheet) {
            // 没有卡片可回: 回右上角按钮, 绝不落到首卡。胶囊请求也补两帧, 避开节点还没使能
            // 那一帧请求被吞、随后首卡 autoFocus/焦点重搜把焦点抢走。
            // 例外: 浮层垫在个性化面板下, 焦点由面板自己还回去, 这里不碰胶囊。
            // 从控制中心胶囊打开的, 关闭后必须回胶囊; topBarReq 在直播态会优先落最左弹幕开关,
            // 不能拿它兜底, 否则退出控制中心焦点跑到弹幕显示按钮上。
            val restoreReq = if (fromControlCenterPill) pillRequester else topBarReq
            var tries = 0
            while (tries < 3) {
                runCatching { restoreReq.requestFocus() }
                withFrameNanos { }
                tries++
            }
        }
        // 焦点已经到位, 但卡片自己的 focused 状态要到下一帧才被 onFocusChanged 写进来:
        // 这一帧就撤掉过渡的话, 卡片会按"没选中"算一次弹簧缩小。多等一帧再收工。
        withFrameNanos { }
        withFrameNanos { }
        DiagLog.i("控制中心调试: 浮层恢复完成 focused=$focusedKey")
        restoringFocus = false
        savedOverlayKey = null
        savedOverlayIndex = 0
        overlayFromCard = false
        backingSheet = false
    }

    // A folder whose last app left closes.
    LaunchedEffect(overlay, vm.folderApps) {
        val open = (overlay as? Overlay.Folder)?.id ?: (overlay as? Overlay.AppMenu)?.inFolder ?: return@LaunchedEffect
        if (vm.folderApps[open].isNullOrEmpty()) vm.overlay = Overlay.None
    }
    // An app vanished from under the focus (uninstalled or hidden): take its neighbour.
    LaunchedEffect(apps) {
        if (kidsLock != null) return@LaunchedEffect
        if (focusedKey != null && apps.none { it.key == focusedKey } && overlay == Overlay.None) {
            withFrameNanos { }
            focusApp(lastFocusedIndex)
        }
        // While moving, focus follows the app to its new slot.
        moving?.let { withFrameNanos { }; runCatching { requester(it).requestFocus() } }
    }
    // Moving starts from the menu, which is still on screen for a frame: focus the app once it is gone.
    LaunchedEffect(moving) {
        val key = moving ?: return@LaunchedEffect
        withFrameNanos { }
        runCatching { requester(key).requestFocus() }
    }
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    var initialFocusDone by remember { mutableStateOf(false) }
    LaunchedEffect(windowFocused, vm.homeFocusTarget, vm.loaded, apps.size, kidsLock) {
        // 锁屏由 KidsLockScreen 自己占焦点, 桌面首焦/目标切换都不抢。
        // kidsLock 入 key: 锁屏打断期间跳过了首焦置位, 解开后 effect 重跑把 initialFocusDone 补位,
        // 否则顶部胶囊一直被 initialFocusDone=false 挡在焦点树外, 直播卡按 UP 落空碰边。
        if (kidsLock != null) return@LaunchedEffect
        if (windowFocused && vm.loaded && vm.homeFocusTarget >= -2 && vm.homeFocusTarget != -1) {
            // 等两帧: 避开HOME键onPause/onResume生命周期切换, 确保焦点请求在稳定窗口执行
            withFrameNanos { }
            withFrameNanos { }
            dragged = false
            val target = vm.homeFocusTarget
            when {
                target == 0 -> {
                    scroll.snapTo(0f)
                    focusApp(0)
                }
                target == -2 -> {
                    scroll.snapTo(0f)
                    focusApp(0)
                }
            }
            vm.homeFocusTarget = -1
            initialFocusDone = true
        } else if (windowFocused && vm.loaded && apps.isNotEmpty() && !initialFocusDone) {
            // 启动时直接聚焦第一个卡片, 不要先聚焦右上角pill再跳过去。
            // 冷启动首卡可能还没挂上 FocusRequester, 一次 requestFocus 会被吞掉; 逐帧重试到真的
            // 拿到焦点为止, 这样遮罩撤下时高亮已经在首卡上, 不会先空一下再跳过来。
            var tries = 0
            while (focusedKey == null && tries < 10) {
                withFrameNanos { }
                focusApp(0)
                tries++
            }
            initialFocusDone = true
        }
    }

    // 遮罩揭开瞬间再补一次: 冷启动时焦点树在遮罩后面可能还没拿到窗口焦点, 提前的请求会落空;
    // revealed 翻 true、卡片已就位后, 若仍没有卡片焦点, 再逐帧请求首卡。
    LaunchedEffect(BootVeil.revealed, overlay, apps.size) {
        if (!BootVeil.revealed || overlay != Overlay.None || apps.isEmpty() || kidsLock != null) return@LaunchedEffect
        if (focusedKey != null) return@LaunchedEffect
        var tries = 0
        while (focusedKey == null && tries < 6) {
            withFrameNanos { }
            focusApp(0)
            tries++
        }
    }

    BackHandler(enabled = overlay == Overlay.None && moving == null && !vm.uiHidden && !dmPanelOpen && !switchMenuOpen && !dmSendOpen) {
        // tvOS: Back from inside the grid returns to the top row; Back on the top row starts the
        // screensaver. A grid scrolled by touch counts as being inside it.
        val scrolled = dragged && scroll.value > 1f
        dragged = false
        // Handled even when that is turned off: unhandled, Back would close Home itself.
        if (focusedRow > 0 || scrolled) focusApp(focusedIndex.coerceAtLeast(0) % columns)
        else if (AerialSettings.backStartsScreensaver) onStartScreensaver()
    }

    // ===== 手动快速隐藏UI：10秒内按返回键立刻藏 =====
    BackHandler(enabled = channelPreviewVisible && focusedPkg in AerialSettings.liveAppPackages && !vm.uiHidden && overlay == Overlay.None && moving == null && !dmPanelOpen && !switchMenuOpen && !dmSendOpen) {
        // 退场前焦点在顶部条(胶囊/弹幕)还是卡片, 决定退场段卡片要不要禁用挡重搜。
        retireFromBar = pillFocused || dmFocused
        vm.uiHidden = true
        backHideAt = System.currentTimeMillis()
        // 焦点在胶囊或弹幕按钮上: 都不立刻钉回直播载体卡, 等顶部条淡出到透明后再转焦,
        // 避免按钮还在隐、卡片已经先点亮; 下次恢复 UI 焦点直接落在卡片, 不先跳回顶部按钮。
        pendingReturnLive = true
        pillFocused = false
    }

    // 二级菜单返回键关闭，回到纯直播画面（不显示一级UI）
    BackHandler(enabled = overlay is Overlay.LiveSourceMenu) {
        DiagLog.i("控制中心调试: 直播菜单返回键关闭至 None")
        vm.overlay = Overlay.None
        vm.uiHidden = true // 关闭二级菜单后保持UI隐藏
    }

    BackHandler(enabled = channelPreviewVisible && vm.uiHidden && overlay == Overlay.None && focusedPkg in AerialSettings.liveAppPackages && !dmPanelOpen && !switchMenuOpen && !dmSendOpen) {
        vm.uiHidden = false
        retireFromBar = false
    }
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .drawWithContent { drawContent() }
            .onPreviewKeyEvent { e ->
                lastKeyTime = System.currentTimeMillis()
                // 锁屏核心按钮还没落位、且密码框没接管时: 整屏祖先先吃掉方向/确认/菜单等键,
                // 不下放给下层残留节点。遮罩子树此时不在焦点链上, 只能由根层兜底, 避免第一下
                // 确定键落到下层应用菜单/卡片。密码框(Pin)自己持焦时放行, 由 PinPad 响应数字键。
                if (kidsLock != null && !lockFocused && overlay !is Overlay.Pin) {
                    DiagLog.i("锁屏根层吞键 code=${e.nativeKeyEvent.keyCode} type=${e.type} lockFocused=$lockFocused overlay=$overlay 焦点=${focusTag()}")
                    return@onPreviewKeyEvent true
                }
                // ===== UI隐藏时按键逻辑 =====
                if (channelPreviewVisible && vm.uiHidden && focusedPkg in AerialSettings.liveAppPackages) {
                    // 任何浮层(CC/个性化/隐藏应用等)都透传，不能被"恢复UI"逻辑吞掉第一个键
                    if (overlay !is Overlay.None && overlay !is Overlay.LiveSourceMenu) return@onPreviewKeyEvent false
                    if (e.type == KeyEventType.KeyDown) {
                        when (e.nativeKeyEvent.keyCode) {
                            // 菜单键：二级菜单没开就开，开了就透传给卡片呼出上下文菜单
                            NativeKeyEvent.KEYCODE_MENU -> {
                                if (overlay is Overlay.LiveSourceMenu) return@onPreviewKeyEvent false
                                Sounds.select()
                                vm.overlay = Overlay.LiveSourceMenu
                            }
                            // 返回键：二级菜单开着就透传给BackHandler关菜单，没开才恢复UI
                            NativeKeyEvent.KEYCODE_BACK -> {
                                if (overlay is Overlay.LiveSourceMenu) return@onPreviewKeyEvent false
                                vm.uiHidden = false
                            }
                            // 音量键透传
                            NativeKeyEvent.KEYCODE_VOLUME_UP, NativeKeyEvent.KEYCODE_VOLUME_DOWN,
                            NativeKeyEvent.KEYCODE_VOLUME_MUTE -> return@onPreviewKeyEvent false
                            // 主页键：回到一级菜单
                            NativeKeyEvent.KEYCODE_HOME -> {
                                if (overlay is Overlay.LiveSourceMenu) vm.overlay = Overlay.None
                                vm.uiHidden = false
                            }
                            // 方向键/确认键：二级菜单开着就透传给卡片，没开才恢复UI
                            else -> {
                                if (overlay is Overlay.LiveSourceMenu) return@onPreviewKeyEvent false
                                vm.uiHidden = false
                            }
                        }
                    } else {
                        // KeyUp：二级菜单开着时透传给卡片（确定键需要KeyUp触发）
                        if (overlay is Overlay.LiveSourceMenu) return@onPreviewKeyEvent false
                    }
                    return@onPreviewKeyEvent true
                }

                // The remote takes the grid back from the finger: scroll follows focus again.
                // Back leaves it to BackHandler, which needs to know the grid was dragged
                // (gesture navigation sends Back as a key too).
                if (e.nativeKeyEvent.keyCode != NativeKeyEvent.KEYCODE_BACK) dragged = false
                // Moving takes the remote here rather than on the moving tile: the tile does not
                // always get focus back when the menu closes, and focus then landed on the first
                // tile, which moved focus instead of the app (#58).
                if (moving != null) {
                    val code = e.nativeKeyEvent.keyCode
                    if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent code != NativeKeyEvent.KEYCODE_HOME
                    when (code) {
                        NativeKeyEvent.KEYCODE_DPAD_LEFT -> vm.moveBy(-1)
                        NativeKeyEvent.KEYCODE_DPAD_RIGHT -> vm.moveBy(1)
                        NativeKeyEvent.KEYCODE_DPAD_UP -> vm.moveBy(-columns)
                        NativeKeyEvent.KEYCODE_DPAD_DOWN -> vm.moveBy(columns)
                        NativeKeyEvent.KEYCODE_BACK, NativeKeyEvent.KEYCODE_DPAD_CENTER,
                        NativeKeyEvent.KEYCODE_ENTER, NativeKeyEvent.KEYCODE_NUMPAD_ENTER -> vm.endMove()
                        else -> return@onPreviewKeyEvent false
                    }
                    return@onPreviewKeyEvent true
                }
                if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (e.nativeKeyEvent.keyCode) {
                    NativeKeyEvent.KEYCODE_MENU -> {
                        if (homeBlocked) return@onPreviewKeyEvent true
                        // On an app tile, Menu opens that app's menu (AppTile): remotes whose held
                        // OK never reads as held had no other way to it (issue #28). Control
                        // Center stays one press up, on the status pill, where Menu still opens it.
                        if (overlay == Overlay.None && !pillFocused && focusedIndex >= 0) return@onPreviewKeyEvent false
                        // Inside a folder, Menu is the focused app's, as on Home.
                        if (overlay is Overlay.Folder) return@onPreviewKeyEvent false
                        Sounds.select()
                        vm.overlay = if (overlay is Overlay.ControlCenter) {
                            if (liveMenuOpen) Overlay.LiveSourceMenu else Overlay.None
                        } else Overlay.ControlCenter()
                        true
                    }
                    NativeKeyEvent.KEYCODE_DPAD_DOWN -> {
                        // 焦点在第一排直播卡上按下键: 离开是明确的下一步, 直播立刻收,
                        // 不用像左右移卡那样等卡片缩放动画播完。
                        if (previewWanted) previewLeaveNow = true
                        false
                    }
                    NativeKeyEvent.KEYCODE_SETTINGS -> {
                        // The remote's gear key reaches Home where no firmware answers it: a stock
                        // Android TV launcher opens the settings on it, and with Aerial as Home it did
                        // nothing (Riviera RLED-GLT32TPQ10, MediaTek, Android 14, issue #1190).
                        // Kids and Elders mode keeps the settings shut, as Control Center does.
                        if (homeBlocked || Restricted.active) return@onPreviewKeyEvent true
                        vm.whenUnlocked {
                            LaunchFallback.arm(SystemProbe.settingsFallbacks(appContext))
                            onOpen(SystemProbe.settingsIntent(appContext))
                        }
                        true
                    }
                    NativeKeyEvent.KEYCODE_TV_INPUT -> {
                        // Kids and Elders mode switches only to the inputs it shows, as tiles.
                        if ((homeBlocked || Restricted.active) && !firmwareInputPanel) return@onPreviewKeyEvent true
                        // TCL's firmware opens its own input panel on this key; answering it here
                        // as well drew both panels at once (TCL MT5879, PR #334).
                        if (firmwareInputPanel) return@onPreviewKeyEvent false
                        // With no inputs listed to Android, the key opens the TV's own input panel,
                        // as Control Center's Inputs button does: the key reached Aerial and only
                        // showed an empty Inputs page (Philips 75PUF6393/T3, TV838, MStar, Android
                        // 6, issue #1580, the reporter's log on 1.99).
                        Sounds.select()
                        vm.overlay = if (vm.sources.isEmpty() && SystemProbe.openInputPicker(appContext)) Overlay.None
                        else Overlay.ControlCenter(CcPage.Inputs)
                        true
                    }
                    else -> false
                }
            },
    ) {
        val rows = (apps.size + columns - 1) / columns
        // With a single row of apps the two-row layout would leave the bottom of the screen empty.
        val oneRow = AerialSettings.oneRowHome || rows <= 1
        // In two rows the second is on screen already: down to it stays on the shelf, under the
        // same picture and plate, and only the row after it goes into the grid (issue #633: the
        // grid's frosted picture flashed up on the way to an app in the second row).
        val inGrid = focusedRow >= if (oneRow) 1 else 2
        // With every name shown, the top row's go on its glass plate, which grows to hold them.
        val plateNames = AerialSettings.showAllNames && AerialSettings.homePlate
        val peek = AerialSettings.peekNextRow
        val hasPlate = AerialSettings.homePlate
        val largeClock = AerialSettings.largeClock
        val clockRightNow = AerialSettings.clockRight
        val metrics = remember(maxWidth, maxHeight, columns, oneRow, plateNames, peek, hasPlate, largeClock, clockRightNow) {
            GridMetrics(maxWidth, maxHeight, columns, oneRow, plateNames, peek, hasPlate, largeClock, clockRightNow)
        }
        val collapsePx = with(density) { metrics.collapse.toPx() }

        // 上游 v1.75 修复：两行书架时滚动距离少一行，避免第一行被 pill 切掉一半
        val target = with(density) { metrics.scrollFor(if (inGrid) focusedRow - (metrics.shelfRows - 1) else 0, rows).toPx() }
        // shelf lift 动画值不用 by 委托：它只在 offset {} 布局阶段读取，
        // 动画期间（spring ~300ms）不应每帧重组整个 BoxWithConstraints 内容树，
        // 而是触发 relayout（和 scroll 一样，只重排不重组）。
        val liftState = animateFloatAsState(
            with(density) { if (focusedRow > 0 && !inGrid) metrics.shelfLift.toPx() else 0f },
            if (reduced) snap() else spring(dampingRatio = 1f, stiffness = 280f), label = "shelf-lift",
        )
        val maxScroll = with(density) { metrics.scrollFor(rows - 1, rows).toPx() }.coerceAtLeast(0f)
        LaunchedEffect(maxScroll) { scroll.updateBounds(0f, maxScroll) }
        val pastShelf by remember(collapsePx) { derivedStateOf { scroll.value > collapsePx / 2 } }
        val decay = rememberSplineBasedDecay<Float>()
        LaunchedEffect(target, dragged) {
            if (dragged) return@LaunchedEffect
            if (reduced) scroll.snapTo(target)
            // A spring keeps its velocity when a quick second press retargets it mid-flight. At 170
            // a row took about 300 ms to get 90% of the way and half a second to settle.
            else scroll.animateTo(target, spring(dampingRatio = 1f, stiffness = 280f))
        }
// The folder open, or under its app's menu.
        val openFolder = (overlay as? Overlay.Folder)?.id ?: (overlay as? Overlay.AppMenu)?.inFolder
        val folderOpen = overlay is Overlay.HiddenApps || overlay is Overlay.HiddenLiveSources || openFolder != null
        val ccOpen = overlay is Overlay.ControlCenter
        var sheetIn by remember { mutableStateOf(false) }
        var sheetWarm by remember { mutableStateOf(false) }
        // Folders open on Home frosted, as on tvOS; Control Center keeps Home sharp, dimmed.
        val backdropFrost by animateFloatAsState(
            if (folderOpen) 1f else 0f,
            tween(320, easing = Motion.EaseOut), label = "backdrop-frost",
        )
        val backdropVeil by animateFloatAsState(
            if (ccOpen) 1f else 0f,
            tween(320, easing = Motion.EaseOut), label = "backdrop-veil",
        )
        // With Control Center open, Home is still: once the panel is in, a picture of it stands in
        // for it, one full-screen image a frame instead of every tile again under the panel
        // (MiTV-MFTR0: GPU 18-21 ms a frame drawing Home under it, as against 9-15 ms frosted).
        // Taken again now and then for the clock. Not before Android 7: on Android 6 the picture's
        // ImageReader surface leaves a RenderNode that the finalizer thread later frees together
        // with GPU layers, and hwui aborts with "Wrong thread!" (MiTV4-ANSM0, Android 6.0.1,
        // issue #466: the reporter rebuilt the same steps in a small app and got the same 16 frames).
        val homeLayer = rememberGraphicsLayer()
        var homeShot by remember { mutableStateOf<ImageBitmap?>(null) }
        val sourceInput = Wallpapers.sourceInput
        LaunchedEffect(ccOpen, sourceInput) {
            homeShot = null
            if (!ccOpen || Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return@LaunchedEffect
            // CC打开时不截图，直接显示实时视频(无论直播透流还是动态壁纸)
            return@LaunchedEffect
        }

        val ambientApp = apps.getOrNull(focusedIndex) ?: apps.firstOrNull()

        // 个性化面板是否还开着(含它开出来的子页): 进面板置 true, 回到 Home 或别的浮层置 false。
        var personalizeOpen by remember { mutableStateOf(false) }
        LaunchedEffect(overlay) {
            when (overlay) {
                is Overlay.Wallpaper -> personalizeOpen = true
                is Overlay.AppMenu, is Overlay.LiveSourceMenu, is Overlay.Folder -> Unit
                else -> personalizeOpen = false
            }
        }

        val dragState = rememberDraggableState { delta ->
            dragged = true
            scope.launch(start = CoroutineStart.UNDISPATCHED) { scroll.snapTo(scroll.value - delta) }
        }
        // 上游 v1.75：移动壁纸的影片渲染（从 Box 内挪到 Box 外，在最底层绘制）
        // 个性化面板打开时壁纸照旧播: 面板是模糊的, 后面停一张图反而明显 (owner, 2026-11-11)
        // 上下文菜单(长按卡片)只是压在 Home 上的一个小面板, 壁纸照旧播
        // 一级菜单卡片"移动"模式和直播菜单(含菜单里移动卡片)都只是压在 Home 上的浮层, 壁纸照旧播:
        // 以前这里挡了 moving==null 且不认 LiveSourceMenu, 一进"移动"整块壁纸就冻住, 移动完才继续。
        // 家长密码框只是个临时层: 它盖着的时候不要让视频壁纸停下 —— 停一次之后, 从密码框
        // 回到面板/桌面经常接不上, 表现就是"用过设置密码/输入密码之后壁纸不动了"。
        // (个性化面板本身开着时仍然照旧暂停, 那是为了看清选项; 这种情况由下面 personalizeOpen 管。)
        val filmMoves = vm.filmFront && (overlay == Overlay.None || overlay is Overlay.ControlCenter ||
            // 儿童与长辈模式的设置页和锁屏都是叠在面板上的临时层, 和密码框一样不让壁纸停:
            // 停一次再回来经常接不上, 表现就是"退出面板以后壁纸不动了"。
            overlay is Overlay.Kids ||
            (overlay is Overlay.Pin && !personalizeOpen) ||
            // 个性化面板和它下面的子页(隐藏的卡片、隐藏的直播源)打开时, 视频壁纸停下来:
            // 一整页选项要看清楚, 后面一帧帧在动太扰。关上就自己接着播。
            (!personalizeOpen && (overlay is Overlay.AppMenu || overlay is Overlay.Folder ||
                overlay is Overlay.LiveSourceMenu)) || (overlay is Overlay.Wallpaper && !personalizeOpen)) &&
            (!vm.screensaverVisible || videoSaver) && !pastShelf && !inGrid &&
            // 直播画面真的放出来之后才停壁纸影片: 否则视频壁纸的影片层会压住直播画面;
            // 直播还在加载(或没源)的时候壁纸照旧播, 不能因为停在直播卡片上就冻住
            !(channelPreviewVisible && liveReadyState.value)
        // Nothing over Home blurs it: a paused film stays.
        // 个性化/子页打开时影片停下来, 也要让停下的那一帧留在原处, 不能露出底下的静态层。
        val filmStandsIn = overlay == Overlay.None || overlay is Overlay.ControlCenter || overlay is Overlay.Wallpaper ||
            overlay is Overlay.Pin || overlay is Overlay.Kids ||
            (overlay is Overlay.AppMenu && overlay.inFolder == null)
        when {
            Wallpapers.selectedId == Wallpapers.LIVE -> LiveWallpaper(
                moving = filmMoves,
                keep = vm.filmFront && (!vm.screensaverVisible || filmSaver),
                cover = filmCover,
                hold = filmSaver && vm.filmFront,
                standIn = filmStandsIn,
                panel = overlay != Overlay.None,
                otherFormatSaver = vm.screensaverVisible && !filmSaver && Wallpapers.screensaver == ScreensaverMode.Aerial &&
                    !AerialFormats.screensaverCarriesWallpaper(appContext),
                lastInputAt = { vm.lastInputAt },
                live = liveFilm,
            )
            Wallpapers.isVideo() -> key(Wallpapers.selectedId, Wallpapers.collectionVersion) {
                VideoWallpaper(
                    moving = filmMoves,
                    keep = vm.filmFront && (!vm.screensaverVisible || filmSaver || videoSaver),
                    hold = (filmSaver || videoSaver) && vm.filmFront,
                    home = homeVideo,
                    standIn = filmStandsIn,
                    lastInputAt = vm.lastInputAt,
                    cover = filmCover,
                    behindApp = !vm.filmFront,
                )
            }
            sourceInput != null -> SourceWallpaper(sourceInput, show = vm.resumed && !vm.screensaverVisible, cover = filmCover)
        }
        // 二创保留：Control Center 打开时用 home 快照 + 磨砂面板替代实时 Home
        homeShot?.let { shot -> Canvas(Modifier.fillMaxSize()) { drawImage(shot) } }
        PanelBackdrop(Wallpapers.frosted.takeIf { Wallpapers.backdrop != null }, { backdropFrost }, { backdropVeil })
        Box(
            Modifier
                .fillMaxSize()
                .draggable(
                    dragState,
                    Orientation.Vertical,
                    enabled = gridEnabled && rows > 1,
                    onDragStopped = { velocity ->
                        if (!reduced) scroll.animateDecay(-velocity, decay)
                    },
                )
                // While moving an app, a tap on empty space ends the move, as OK does.
                .pointerInput(Unit) { detectTapGestures { if (movingNow != null) vm.endMove() } }
                .graphicsLayer {
                    alpha = if (backdropFrost > 0.999f || homeShot != null) 0f else 1f
                    // UI隐藏时整个桌面所有元素都透明，只留直播画面
                }
                // Recorded while Control Center is open, for the picture that stands in for Home.
                .drawWithContent {
                    if (ccOpen && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        homeLayer.record { this@drawWithContent.drawContent() }
                        drawLayer(homeLayer)
                    } else if (sheetIn) {
                        // Under Personalize's settled sheet, only what shows above it.
                        clipRect(bottom = size.height - SheetCovers.toPx()) { this@drawWithContent.drawContent() }
                    } else drawContent()
                },
        ) {
            // The glass plate under the top row (tvOS 26), the row's full width however few apps
            // there are, which sit at its left: sized to three apps it read as a stray panel (#284).
            // In two rows it holds both: under the top row alone, the second sat beside it on the
            // bare wallpaper, as if left off the shelf.
            // 控制中心和个性化(壁纸)打开时, 玻璃底板不画出来, 免得面板后面还露着一层。
            val plateHidden = overlay is Overlay.ControlCenter || sheetIn
            // 底板的位置照常算出来: 打开控制中心/个性化时不再直接"去掉它", 而是让它跟着
            // uiAlpha 淡出(和二级菜单打开控制中心时一样有过渡), 恢复时同样淡回来。
            val plateRect = if (apps.isEmpty() || !AerialSettings.homePlate) null else with(density) {
                val second = if (metrics.shelfRows > 1) metrics.shelfSecond else 0.dp
                Rect(
                    (metrics.margin - PlatePadH).toPx(),
                    (metrics.topRowY - PlatePadV).toPx(),
                    (metrics.margin + metrics.pitchX * (columns - 1) + metrics.tileW + PlatePadH).toPx(),
                    (metrics.topRowY + metrics.tileH + PlatePadV + metrics.firstGap + second).toPx(),
                )
            }
            val plate = if (!plateHidden) plateRect else null
            // Another wallpaper chosen: nothing shows through until the new one has a frame.
            LaunchedEffect(Wallpapers.selectedId) { filmCover.snapTo(0f) }
            // The aerial film's own glass for the grid: the one playing or stopped, else the one
            // the picture was taken from.
            val pictureClip = remember(Wallpapers.backdrop) { Wallpapers.livePictureSpot()?.first }
            val clip = if (Wallpapers.selectedId == Wallpapers.LIVE) liveFilm.film?.id ?: pictureClip else null
            LaunchedEffect(clip) { Wallpapers.showClipGlass(clip) }
            val clipGlass = Wallpapers.clipGlass?.takeIf { it.first == clip }?.second
            HomeBackground(
                // The chosen wallpaper; in "Follow App" mode, light from the focused app.
                backdrop = Wallpapers.backdrop ?: ambientApp?.art?.backdrop,
                frosted = Wallpapers.frosted.takeIf { Wallpapers.backdrop != null },
                plate = plate,
                scroll = { scroll.value },
                collapse = collapsePx,
                // 只有壁纸本身是视频时, 直播预览才"接管"影片层(遮住壁纸的影片);
                // 静态壁纸没有影片要接管: 永远 0, 既不遮壁纸, 底板也不会因为 cover 被算成看不见。
                cover = { if (!Wallpapers.moves()) 0f else if (channelPreviewVisible && !liveIdleState.value) 1f else filmCover.value },
                // An input's picture gets the shade a picture has; in the grid it gives way to the
                // glass, as any wallpaper does (it cannot be blurred). Not a film, moving or not
                // (the owner, 2026-10-29): since the aerial wallpaper keeps moving under keys
                // (Wallpapers.keepsMoving) it was still shaded here, a full-screen draw each frame
                // (Xiaomi MiTV-MFTR0: GPU 9.8 -> 6.9 ms a frame moving focus over the film).
                shadeMoving = sourceInput != null,
                filmStopped = { filmStopped },
                toSaver = { saverLike },
                filmGlass = (Wallpapers.filmFrost ?: Wallpapers.frosted).takeIf { Wallpapers.moves() && Wallpapers.backdrop != null },
                saverImage = saverImage,
                saverReveal = { saverReveal.value },
                saverPush = { saverPush.value },
                lift = { liftState.value },
                wallpaper = Wallpapers.selectedId,
                glassAwaitsStop = Wallpapers.selectedId == Wallpapers.LIVE && clipGlass == null,
                gridGlass = clipGlass,
                plateOverVideo = channelPreviewVisible,
                // 底板统一由预览之后那一层画 (压在直播画面上, 且跟着 UI 一起隐藏)
                drawPlate = false,
            )

            // Before Android 7 there is no picture of Home under Control Center (issue #466), so the
            // GPU draws every tile again under the panel each frame. 上游 v1.75 修复 #823：
            // Lite 下不再让时钟/图标在面板后淡出（否则 Home 看起来消失了）。
            // ===== 二创：直播预览，只在焦点选中第一排目标应用时组合 =====
            // 用 remember 缓存当前源的查找结果：HomeScreen 因 now 分钟 tick / 焦点变化等
            // 重组时，不必每次都重新遍历 liveSources 列表找 firstOrNull。
            val previewSource = remember(channelPreviewVisible, liveIdleState.value, vm.liveSources, vm.followSources, vm.pendingLiveSourceId, vm.currentLiveSourceId) {
                if (channelPreviewVisible && !liveIdleState.value) {
                    vm.resolveSource(vm.pendingLiveSourceId ?: vm.currentLiveSourceId)
                } else null
            }
            if (channelPreviewVisible) {
                ChannelFocusPreview(
                    source = previewSource,
                    gateOpen = { vm.bootStable },
                    onFallback = {
                        // 非下播(网络抖动/解码失败/卡顿升级)的兜底: 优先挑一个仍开播且不是当前失败源的,
                        // 列表里没有别的开播源再退到第一个别的源; 只剩自己时不切, 返回 null 走"备用源"文案,
                        // 避免提示「央视网」暂时无法播放，请观看「央视网」这种把自己当兜底的重复文案。
                        val curId = previewSource?.id
                        val fb = vm.previewSources.firstOrNull { it.liveStatus == 1 && it.id != curId }
                            ?: vm.previewSources.firstOrNull { it.id != curId }
                        fb?.let { vm.pickSourceById(it.id) }
                        fb?.name
                    },
                    onRevert = { oldId ->
                        // 新源失败: 丢弃挂起, 选中态和高亮留在旧源(本来就在播)。
                        // 恒返回 null: 旧源就是还在播的那个, 不需要"切回去", 预览侧只提示"请继续观看"。
                        vm.cancelPendingLiveSource()
                        null
                    },
                    onReadyChange = { liveReadyState.value = it },
                    onLoadingChange = { liveLoadingState.value = it; vm.liveLoading = it },
                    onStatusRefresh = { vm.checkLiveStatuses(); liveStatusTickState.value++ },
                    onSwitched = { vm.commitPendingLiveSource() },
                    onRevertFail = {
                        // 新源失败回退到旧源时, 自动隐藏的 UI 可能还躲着, 把高亮拉回来;
                        // 焦点已在直播预览载体卡上时不抢回普通应用卡。
                        vm.uiHidden = false
                        if (!(focusedPkg in AerialSettings.liveAppPackages && focusedRow == 0)) focusApp(lastFocusedIndex)
                    },
                    onActuallyPlayingChange = { vm.liveActuallyPlaying = it },
                    // 卡住救场: 切到指定源(和菜单点选同一套, 新流真开播才提交)
                    onPickSource = { id -> vm.pickSourceById(id) },
                    sourcesNow = { vm.previewSources },
                    externalReload = vm.liveQualityReloadTick,
                    // 全灭不再落到普通应用卡: 预览侧进入待机壁纸态(焦点仍留在直播卡), 轮询到开播源后就近唤醒。
                    onMoveOffLiveCard = { },
                    onIdleChange = { liveIdleState.value = it },
                    onGlobalToast = { msg -> vm.showToast(msg) },
                )
            }
            // 静态壁纸: 直播画面还没出帧时 SurfaceView 是黑的, 先盖一层壁纸,
            // 出帧后再淡出 —— 观感是"直播画面直接覆盖在壁纸上", 不会黑一下。
            if (channelPreviewVisible && !Wallpapers.moves()) {
                val still = Wallpapers.backdrop ?: Wallpapers.frosted
                val ready by androidx.compose.animation.core.animateFloatAsState(
                    targetValue = if (liveReadyState.value) 1f else 0f,
                    animationSpec = androidx.compose.animation.core.tween(320),
                    label = "previewStillCover",
                )
                if (still != null && ready < 0.999f) {
                    Canvas(Modifier.fillMaxSize().diagLayer("preview-still")) {
                        drawImage(
                            still,
                            dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()),
                            alpha = 1f - ready,
                            filterQuality = FilterQuality.Low,
                        )
                    }
                }
            }
            // 底板: 只有这一处, 排在直播画面之后(压得住它), 又在 UI 内容之下;
            // 单实例 + 跟着 uiAlpha 走, 焦点在普通卡片和直播预览卡片之间移动时不会闪,
            // 隐藏 UI 时也会跟着一起消失。
            // 直播画面是否已经真的显示(出帧)出来
            val overLive = channelPreviewVisible && liveReadyState.value
            if (plateRect != null) {
                // 静态壁纸: 底板照旧从壁纸取色(磨砂帧那一块)。
                // 视频壁纸: 底板用二级菜单那块中性灰(不带影片/壁纸的颜色)。
                val videoWall = Wallpapers.selectedId == Wallpapers.LIVE ||
                    Wallpapers.selectedId.startsWith(Wallpapers.VIDEO_PREFIX)
                val plateFrost = Wallpapers.frosted.takeIf { Wallpapers.backdrop != null }
                val greyGlass = remember(Wallpapers.backdrop) { frostGreyGlass() }
                // 跟着 uiAlpha 一起走: 隐藏 UI / 打开浮层时和卡片同时淡出, 不会单独留在屏幕上
                Box(Modifier.fillMaxSize().graphicsLayer { alpha = uiAlpha }) {
                    HomePlate(
                        // 压在直播画面上时, 底板要变成半透明的玻璃(磨砂+烟灰+亮边),
                        // 不管壁纸本身是静态还是视频, 不能盖一层不透明的壁纸板
                        // 静态壁纸切到直播预览时不换玻璃图: 沿用同一张磨砂片, 避免底板闪一下;
                        // 只在上面叠烟灰和亮边(半透明地压在直播画面上)。
                        glass = if (videoWall) greyGlass else (plateFrost ?: greyGlass),
                        // 压在直播画面上时磨砂片必须是中性灰, 不能是壁纸色。
                        // 静态壁纸: 等直播画面真的出来(overLive)再切, 画面没换之前底板不先变。
                        film = if (videoWall || overLive) greyGlass else (plateFrost ?: greyGlass),
                        filmPlate = videoWall || overLive,
                        deepSmoke = false,
                        stillOverFilm = false,
                        plate = plateRect,
                        scroll = { scroll.value },
                        collapse = collapsePx,
                        cover = { if (!Wallpapers.moves()) 0f else if (channelPreviewVisible && !liveIdleState.value) 1f else filmCover.value },
                        filmStopped = { filmStopped },
                        toSaver = { saverLike },
                        lift = { liftState.value },
                    )
                }
            }

            Box(
                Modifier
                    .fillMaxSize()
                    .offset { IntOffset(0, -scroll.value.roundToInt()) },
                // 淡出不在这里整层做: 每张卡片按屏保那一套逐列错峰淡出、下沉(见 saverFade)
            ) {
                val clockRight = AerialSettings.clockRight
                // The large clock stands over the top row; the small one is the time and weather in
                // one line, top left or beside the pill, so the wallpaper keeps the screen.
                if (AerialSettings.largeClock) {
                    ShelfClock(
                        now = now,
                        alignEnd = clockRight,
                        modifier = Modifier
                            .diagLayer("clock")
                            .align(if (clockRight) Alignment.TopEnd else Alignment.TopStart)
                            .padding(horizontal = metrics.margin)
                            .padding(top = metrics.clockY)
                            // No offscreen buffer while it fades: it would be the clock's capBox, and the
                            // Chinese, the icon and the shadows above and below it were cut off (#727).
                            .graphicsLayer {
                                alpha = 1f - (scroll.value / collapsePx * 1.6f).coerceIn(0f, 1f)
                                compositingStrategy = CompositingStrategy.ModulateAlpha
                            },
                        toSaver = { maxOf(clockToSaver.value, overlayAmt) },
                        saving = vm.screensaverVisible,
                        away = carrying,
                    )
                } else if (!clockRight) {
                    CornerClock(
                        now = now,
                        modifier = Modifier
                            .diagLayer("clock")
                            .padding(start = metrics.margin, top = 28.dp)
                            .graphicsLayer {
                                alpha = 1f - (scroll.value / collapsePx * 1.6f).coerceIn(0f, 1f)
                                compositingStrategy = CompositingStrategy.ModulateAlpha
                            },
                        toSaver = { saverLike },
                        saving = vm.screensaverVisible,
                    )
                }

                // The rows below the shelf stay out of sight until Home scrolls to them: in one row
                // unless set to peek; in two rows always, as the second row already shows there are more.
                val hiddenFrom = when {
                    // 双排 + "下一排": 第三排也要组合出来, 否则底部没有卡片可露
                    !oneRow -> if (peek) columns * 3 else columns * 2
                    !peek -> columns
                    else -> Int.MAX_VALUE
                }
                apps.forEachIndexed { index, app ->
                    key(app.key) {
                        val (x, y) = metrics.slot(index, onTop = !inGrid)
                        val slotPx = with(density) { IntOffset(x.roundToPx(), y.roundToPx()) }
                        val slot = animateIntOffsetAsState(
                            slotPx,
                            spring(dampingRatio = 0.86f, stiffness = Spring.StiffnessMediumLow),
                            label = "slot",
                        )
                        val saverFade = { ((saverLike - 0.05f * (index % columns)) / 0.6f).coerceIn(0f, 1f) }
                        // 只有卡片自己的浮层(应用菜单/文件夹/直播二级菜单)才算"这张卡打开的浮层"。
                        val cardOverlay = overlay is Overlay.AppMenu || overlay is Overlay.Folder ||
                            overlay is Overlay.LiveSourceMenu
                        AppTile(
                            app = app,
                            width = metrics.tileW,
                            height = metrics.tileH,
                            focusRequester = requester(app.key),
                            focusUp = if (app.packageName in AerialSettings.liveAppPackages) {
                                if (index / columns == 0) topBarReq else requester(apps[index - columns].key)
                            } else null,
                            // 恢复窗口里只有"要回去的那张卡"可聚焦: 面板节点撤掉的那一帧,
                            // Compose 的焦点搜索只能落到它, 不会先落到首卡再被拉回来。
                            // 二级菜单退场淡出段(liveMenuHidden=false): 菜单还没完全藏住, 背景卡
                            // 一律不可聚焦, 等 onMenuHidden 放开后再只放目标卡 —— 避免淡出途中卡片
                            // 先被焦点搜索点亮、用户看到菜单还在隐、卡片已先亮。
                            // 一级沉浸隐藏退场段: 顶部条还没淡出到透明时, 只有"从顶部条退场"才把背景
                            // 卡片禁用, 否则弹幕按钮一失焦, 焦点重搜立刻落到唯一候选卡片并先点亮,
                            // 用户看到按钮还在隐、卡片已先亮。透明后再放开, 由延后转焦 effect 归回卡片。
                            // 若退场前焦点本来就在卡片上(retireFromBar=false), 卡片保持持焦不禁用:
                            // 禁用会把现有焦点摘掉、选中态缩回, 用户看到卡片中途缩小。
                            enabled = when {
                                // 发送弹幕弹窗打开期间, 背景卡片一律退出焦点树, 避免弹窗输入框抢焦时
                                // 焦点重搜回落到卡片上(真机表现: 弹窗已开, 焦点仍留在上层/背景卡)。
                                dmSendOpen -> false
                                restoreHold -> if (!liveMenuHidden) false else app.key == restoreKey
                                homeRetiring && pillAlpha > 0.01f && retireFromBar -> false
                                else -> gridEnabled
                            },
                            moving = moving == app.key,
                            // 二级菜单打开期间, 原来停留的那张卡片保持选中态: 否则焦点被浮层抢走后
                            // 它会先缩回, 关掉菜单再放大, 看到"短暂缩小一下"。缩放也不演过渡,
                            // 状态跳变直接到位。只在这种浮层是从卡片上打开时才算: 从右上角控制中心
                            // 按钮打开的情况下, 上一次停留的卡片不该突然亮起来。
                            // 从直播菜单那颗胶囊打开控制中心时, 焦点同样不在卡片上(在按钮上), 连同
                            // 从面板退回直播菜单那一帧一起按住, 不然那一下就是"卡片突然变大"。
                            // 个性化面板、家长密码、儿童与长辈模式都不是"从某张卡片上打开"的浮层:
                            // 它们盖上来的时候, 上一次停留的那张卡不能继续按选中尺寸画 ——
                            // 面板背景是半透明的, 底下那张突然变大的卡看得一清二楚。
                            // 浮层关闭的恢复/settling 窗口里也要继续按住预选态: 菜单一摘 overlay 立刻变 None,
                            // cardOverlay 同步失效, 若只认它, 来源卡会先缩回 1f 再等焦点归还放大,
                            // 看到"关闭菜单瞬间应用卡缩小一下"(直播菜单由自己先还焦, 不暴露这一下)。
                            preFocus = (cardOverlay || restoringFocus || overlaySettling) &&
                                (overlay != Overlay.None || restoringFocus || overlaySettling) &&
                                overlayFromCard && app.key == savedOverlayKey &&
                                !(ccFromMenu && (overlay is Overlay.ControlCenter || overlay is Overlay.LiveSourceMenu)),
                            // 浮层打开期间这张卡的外观冻结在打开前那一帧(见 AppTile.holdLook):
                            // 就算上面的 preFocus 或者别的什么在打开那一帧算错, 也不会瞬间跳到
                            // 选中尺寸 —— 那一下就是"打开控制中心瞬间直播卡变大, 白框和名字一起亮"。
                            holdLook = cardOverlay && overlay != Overlay.None,
                            // 面板/密码框/儿童长辈界面盖着: 底下卡片一律按"没选中"画, 不再停在放大态。
                            forcedIdle = overlay is Overlay.Wallpaper || overlay is Overlay.Kids ||
                                overlay is Overlay.Pin,
                            snapScale = overlay != Overlay.None || restoringFocus || overlaySettling,
                            autoFocus = coldStart && index == 0,
                            bootStable = vm.bootStable,
                            opacity = { 1f - saverFade() },
                            onFocused = {
                                DiagLog.i("控制中心调试: 背景卡片获焦 key=${app.key} overlay=$overlay")
                                focusedKey = app.key
                                lastFocusedIndex = index
                                pillFocused = false
                                vm.setFocusedAppKey(app.key)
                            },
                            onClick = { bounds ->
                                val mover = moving
                                if (mover == null) {
                                    val folder = app.folder
                                    if (folder == null) onLaunch(app, bounds)
                                    else {
                                        // Closing the folder comes back to its tile.
                                        focusAfterOverlay = app.key
                                        indexAfterOverlay = index
                                        vm.overlay = Overlay.Folder(folder.id)
                                    }
                                }
                                // While moving, tapping a tile puts the app there; tapping the app
                                // itself is done.
                                else if (mover == app.key) vm.endMove()
                                else {
                                    vm.moveBy(index - apps.indexOfFirst { it.key == mover })
                                    runCatching { requester(mover).requestFocus() }
                                }
                            },
                            onLongPress = { bounds ->
                                // 锁定主页时不给菜单(顺带提示在哪解锁), 免得误移动/误隐藏/误卸载
                                if (moving == null && !vm.uiHidden && !Restricted.active && !vm.noteHomeLocked()) {
                                    focusAfterOverlay = app.key
                                    indexAfterOverlay = index
                                    vm.overlay = Overlay.AppMenu(app.key, bounds ?: Rect.Zero)
                                }
                            },
                            modifier = Modifier
                                .diagLayer("tiles")
                                // Lifted on the shelf with the plate; the clock above stays put.
                                .offset { slot.value - IntOffset(0, liftState.value.roundToInt()) }
                                // Into the screensaver, the apps go left to right, sinking a little.
                                // Opacity lives in the tile's own layers: another layer around it dropped
                                // the focus zoom and rounded clip on Android 9 (issue #725).
                                // 6.6 曾把这里换成 graphicsLayer.translationY 想省掉每帧重排的开销,
                                // 但同时把下沉限定成"只有真进屏保才做" —— BACK 隐藏 UI 于是只剩淡出,
                                // 逐列错峰那套动作没了, 观感直接退化。动画优先, 原样回退。
                                .offset { IntOffset(0, (saverFade() * 18.dp.toPx()).roundToInt()) }
                                .then(
                                    if (index >= hiddenFrom) Modifier.graphicsLayer {
                                        alpha = (scroll.value / collapsePx * 2.5f).coerceIn(0f, 1f)
                                        // No offscreen buffer: it would clip the focus frame to the tile.
                                        compositingStrategy = CompositingStrategy.ModulateAlpha
                                    } else Modifier,
                                ),
                            rowEnd = index % columns == columns - 1 || index == apps.lastIndex,
                            // On the glass plate only with every name shown (an earlier build showed
                            // the focused one alone there, but it sat oddly on the glass).
                            showName = plate == null || index >= columns * metrics.shelfRows || plateNames,
                            nameOnPlate = plate != null && index < columns * metrics.shelfRows,
                        )
                    }
                }
            }
        }




        // 移动提示也走 GlassToast: 和其他磨砂提示同一套从屏底滑上来、滑下去
        val touch = LocalConfiguration.current.touchscreen != Configuration.TOUCHSCREEN_NOTOUCH
        val moveHint = stringResource(if (touch) R.string.move_hint_touch else R.string.move_hint)
        GlassToast(
            message = if (moving != null) moveHint else null,
            modifier = Modifier.align(Alignment.BottomCenter),
        )

        // Once per process, while Home is idle: Control Center, then Personalize, drawn for a few
        // frames, nearly transparent, so that their first opening is not their first draw (see
        // ControlCenter, WallpaperSheet).
        var ccWarm by remember { mutableStateOf(false) }
        LaunchedEffect(vm.loaded) {
            if (!vm.loaded || ControlCenterWarmed.done) return@LaunchedEffect
            while (true) {
                delay(CC_WARM_AFTER_MS)
                val idle = SystemClock.uptimeMillis() - vm.lastInputAt > CC_WARM_AFTER_MS
                // 允许在LiveSourceMenu打开时也预热CC：CC面板在右上角1%透明度，
                // 不会干扰下半屏的卡片；从二级菜单打开CC时就不需要冷启动619ms了
                if (idle && (vm.overlay == Overlay.None || vm.overlay is Overlay.LiveSourceMenu) && !vm.screensaverVisible && vm.resumed) break
            }
            ControlCenterWarmed.done = true
            ccWarm = true
            repeat(3) { withFrameNanos { } }
            ccWarm = false
            // A frame apart, so that the two first draws do not land in the same frame.
            withFrameNanos { }
            if (vm.overlay != Overlay.None) return@LaunchedEffect
            sheetWarm = true
            repeat(3) { withFrameNanos { } }
            sheetWarm = false
        }

        FolderView(
            name = openFolder?.let { id -> apps.firstOrNull { it.folder?.id == id }?.label },
            apps = openFolder?.let { vm.folderApps[it] }.orEmpty(),
            visible = openFolder != null,
            enabled = overlay is Overlay.Folder,
            tileW = metrics.tileW,
            tileH = metrics.tileH,
            gap = metrics.gap,
            columns = columns,
            onLaunch = onLaunch,
            onLongPress = { app, bounds -> if (!vm.noteHomeLocked()) vm.overlay = Overlay.AppMenu(app.key, bounds ?: Rect.Zero, inFolder = openFolder) },
            onDismiss = { vm.overlay = Overlay.None },
            onFocusApp = { app -> vm.setFocusedAppKey(app.key) },
        )

        val menu = overlay as? Overlay.AppMenu
        // A menu opened in a folder closes back to the folder.
        fun closeMenu() { vm.overlay = menu?.inFolder?.let { Overlay.Folder(it) } ?: Overlay.None }
        AppMenu(
            app = menu?.let { vm.entry(it.key) },
            anchor = menu?.anchor,
            inFolder = menu?.inFolder != null,
            folders = vm.folders(),
            onMove = { vm.startMove(it) },
            onHide = { key ->
                closeMenu()
                vm.hide(key)
            },
            onInfo = { closeMenu(); onAppInfo(it) },
            onUninstall = { closeMenu(); onUninstall(it) },
            onUnpin = { key ->
                closeMenu()
                vm.entry(key)?.source?.let { vm.setSourcePinned(it, false) }
            },
            onResetIcon = { key ->
                closeMenu()
                vm.resetIcon(key)
            },
            onBootTarget = { key ->
                closeMenu()
                val entry = vm.entry(key)
                val source = entry?.source
                when {
                    source != null -> vm.chooseBootTarget(sourceId = source.id.takeIf { it != AerialSettings.bootSource })
                    entry != null -> vm.chooseBootTarget(pkg = key.takeIf { it != AerialSettings.bootApp })
                }
            },
            onLiveApp = { key ->
                closeMenu()
                val label = vm.entry(key)?.label ?: key
                val wasIn = key in AerialSettings.liveAppPackages
                AerialSettings.toggleLiveApp(key)
                val msg = if (wasIn) "「$label」已经离开直播预览应用，可重新选择"
                          else "「$label」已经成为直播预览应用，在第一排时有效"
                vm.showToast(msg)
            },
            onSourceDevice = { id, device ->
                closeMenu()
                SourceLooks.chooseDevice(id, device)
            },
            onToFolder = { key, id ->
                val folderKey = vm.putInFolder(key, id)
                // From Home, focus goes to the folder the app went into.
                if (menu?.inFolder == null) focusAfterOverlay = folderKey
                closeMenu()
            },
            onOutOfFolder = { key ->
                vm.takeOutOfFolder(key)
                closeMenu()
            },
            onRenameFolder = { id, name ->
                vm.renameFolder(id, name)
                closeMenu()
            },
            onUngroup = { id ->
                vm.ungroup(id)
                closeMenu()
            },
            onDismiss = { closeMenu() },
        )

        // 收起来的卡片不再用整屏弹层: 入口按钮按下去在个性化面板上浮出一个小窗口
        // (WallpaperSheet 里的 ListWindowLayer), 和选项小窗口同一套气泡。

        // 面板里弹出的家长密码框、儿童/长辈模式设置都盖在面板上: 这时候面板不收起来。
        val panelBehindPin = (overlay is Overlay.Pin || overlay is Overlay.Kids) && sheetBehind
        WallpaperSheet(
            visible = overlay is Overlay.Wallpaper || panelBehindPin,
            // 密码框盖在面板上时, 面板交出焦点、按钮全部不可聚焦, 关掉后按原路还回去。
            holdFocus = panelBehindPin,
            onSettled = { sheetIn = it },
            warm = sheetWarm,
            onDismiss = { vm.overlay = Overlay.ControlCenter() },
            hiddenApps = vm.hiddenApps,
            hiddenLiveSources = vm.hiddenLiveSources,
            // 放回卡片和以前一样要走家长密码(设了密码时)。
            onUnhideApp = { key -> vm.whenUnlocked { vm.unhide(key) } },
            onUnhideLiveSource = { id -> vm.whenUnlocked { vm.unhideLiveSource(id) } },
            // 上锁不需要验证; 解锁在设了家长密码时要先输密码(否则等于绕过密码)
            onHomeLock = { on ->
                if (on == AerialSettings.homeLocked) Unit
                else if (on) AerialSettings.chooseHomeLocked(true)
                else vm.whenUnlocked { AerialSettings.chooseHomeLocked(false); vm.overlay = Overlay.Wallpaper }
            },
            // 儿童与长辈模式: 回到上游那张整屏设置页(面板先收起), 没有家长密码就先设密码。
            onKids = {
                // 没有密码就不能进模式: 进去以后既没有"家长解锁"也没有别的路退出来。
                if (!AerialSettings.pinSet) vm.overlay = Overlay.Pin(PinMode.Create) { vm.overlay = Overlay.Kids }
                else vm.overlay = Overlay.Kids
            },
            // 关于: 版本、更新入口、桌面接管状态都在个性化里(控制中心只在有新版时留一个入口)。
            homeStatus = vm.homeStatus,
            onToast = { msg -> vm.showToast(msg) },
            onStartScreensaver = {
                vm.overlay = Overlay.None
                onStartScreensaver()
            },
            onPin = { on ->
                if (on) vm.overlay = Overlay.Pin(PinMode.Create) { vm.overlay = Overlay.Wallpaper }
                // Kids mode cannot be left without a PIN: it goes with it.
                else vm.whenUnlocked { AerialSettings.choosePin(null); Restricted.chooseEnabled(false); vm.overlay = Overlay.Wallpaper }
            },
        )

        // 上游原生的整屏设置页: 左半是选项, 右半是卡片(直播卡片 / 应用卡片 两个切换式页签)。
        KidsSetupSheet(
            visible = overlay is Overlay.Kids,
            candidates = vm.kidsCandidates,
            onStart = {
                if (!Restricted.enabled) Restricted.chooseEnabled(true)
                Restricted.start()
                vm.overlay = Overlay.None
                vm.homeFocusTarget = 0
                KidsWatch.poke()
            },
            onDismiss = { vm.overlay = Overlay.Wallpaper },
        )

        NoticeBanner(vm.notice, Modifier.align(Alignment.TopCenter).padding(top = 24.dp), vm.noticeGlyph)

        Screensaver(visible = vm.screensaverVisible, apps = apps, now = now, skips = vm.screensaverSkips, carry = when {
                filmSaver -> SaverCarry.Film(liveFilm)
                videoSaver -> SaverCarry.Video(homeVideo)
                stillCarry != null -> stillCarry
                else -> null
            },
        )

        // ===== 新增：直播源选择菜单组件 =====
        LiveSourceMenu(
            // 控制中心盖上来时, 直播菜单和一级界面一样退场(不能还留在面板底下)。
            // 回来那一帧由 startOnPill 接管, 卡片从第一帧就不可聚焦, 不靠"菜单还留着"来稳焦点。
            visible = overlay is Overlay.LiveSourceMenu,
            sources = vm.getAllLiveSources(),
            currentId = vm.currentLiveSourceId,
            onSelect = { s ->
                DiagLog.i("控制中心调试: 直播菜单选中 source=$s")
                vm.pickSourceById(s)
                vm.overlay = Overlay.None
            },
            onMove = { from, to -> vm.moveLiveSource(from, to) },
            onHide = { vm.hideLiveSource(it) },
            onDelete = { vm.removeLiveSource(it) },
            onPickQuality = { id, qn ->
                AerialSettings.chooseLiveQn(id, qn)
                // 只有改的是当前正在看的这一路才需要重新取流; 未观看的直播卡片只记偏好,
                // 不触发加载(否则会白拉一遍流、画面闪一下又回落)
                if (id == vm.currentLiveSourceId) vm.reloadLiveQuality()
                // 浮层由 LiveSourceMenu 自己先还焦点再关, 这里不关
            },
            onDismiss = { DiagLog.i("控制中心调试: 直播菜单关闭"); vm.overlay = Overlay.None },
            onMenuOpenChange = { liveMenuOpen = it },
            onMenuHidden = { liveMenuHidden = true },
            onDmPanelChange = { dmPanelOpen = it },
            onShowSendChange = { dmSendOpen = it },
            onSwitchMenuChange = { switchMenuOpen = it },
            onMovingChange = { liveMoving = it },
            onOpenControlCenter = { vm.ccFromLiveMenu = true; vm.overlay = Overlay.ControlCenter() },
            controlCenterOpen = overlay is Overlay.ControlCenter,
            // 个性化面板、家长密码、儿童与长辈模式盖在菜单上: 菜单里的卡片不能趁机亮起来。
            aboveOpen = overlay is Overlay.Wallpaper || overlay is Overlay.Pin || overlay is Overlay.Kids,
            // 从控制中心退回来的那一帧就要让卡片不可聚焦, 焦点直接归胶囊。
            startOnPill = vm.pillOnMenuReturn,
            onStartOnPillDone = { vm.pillOnMenuReturn = false },
            onGlobalToast = { msg -> vm.showToast(msg) },
            loading = kidsLock == null && liveLoadingState.value && channelPreviewVisible,
            loadingId = vm.pendingLiveSourceId ?: vm.currentLiveSourceId,
            followSources = vm.followSources,
            followLoading = vm.followLoading,
            followLoggedIn = vm.followLoggedIn,
            followAvatarsReady = vm.followAvatarsReady,
            onJumpGroup = {},
            onHomeLocked = { vm.noteHomeLocked() },
            network = { vm.network },
        )
        // 沉浸隐藏延后转焦: 顶部条淡出到透明后再把焦点钉回直播载体卡, 不在淡出途中归还。
        LaunchedEffect(pillVisible, pendingReturnLive) {
            if (!pendingReturnLive || pillVisible || kidsLock != null) return@LaunchedEffect
            snapshotFlow { pillAlpha }.first { it <= 0.01f }
            val liveIdx = currentLiveIdx
            if (liveIdx >= 0) runCatching { requester(apps[liveIdx].key).requestFocus() }
            pendingReturnLive = false
        }
        // 主线程心跳: 延迟回调排在主线程队列, 若主线程被重组/布局/回调占住, 回调就晚到,
        // 间隔随之放大; 只在超阈值时打点, 正常静默不淹诊断缓冲, 用来定位首次退场 329ms 卡顿落在哪一段。
        LaunchedEffect(channelPreviewVisible) {
            var lastTick = System.currentTimeMillis()
            while (true) {
                kotlinx.coroutines.delay(80)
                val now = System.currentTimeMillis()
                val gap = now - lastTick
                if (gap > 150) DiagLog.i("主线程心跳: 间隔=${gap}ms uiHidden=${vm.uiHidden} overlay=$overlay focusKey=$focusedKey")
                lastTick = now
            }
        }
        // 退场卡顿栈采样: 心跳只能证明"主线程被占", 证明不了"被谁占"。进沉浸隐藏后 700ms 内
        // 由 IO 线程反复抓主线程调用栈, 把非空闲栈顶的出现次数聚起来打点 —— 反复出现的那几帧
        // 就是吞掉 220ms 退场动画的那段代码, 直接指到函数行, 不用再靠猜。
        LaunchedEffect(homeRetiring) {
            if (!homeRetiring) return@LaunchedEffect
            val hiddenAt = System.currentTimeMillis()
            withContext(Dispatchers.IO) {
                val main = android.os.Looper.getMainLooper().thread
                val hits = HashMap<String, Int>()
                var samples = 0
                var idle = 0
                while (System.currentTimeMillis() - hiddenAt < 700) {
                    val st = runCatching { main.stackTrace }.getOrNull()
                    samples++
                    if (st == null || st.isEmpty()) { idle++ } else if (st.any { it.methodName == "nativePollOnce" || it.methodName == "epollWait" }) {
                        // 空闲: 主线程停在消息队列等待, 不是卡顿, 不计入热点。
                        idle++
                    } else {
                        val top = st.take(5).joinToString(" <- ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
                        hits[top] = (hits[top] ?: 0) + 1
                    }
                    // 必须留间隔: 抓栈要让主线程走到安全点, 采集本身就会拖慢它, 每 12ms 一次已经够密。
                    Thread.sleep(12)
                }
                val busy = hits.entries.filter { it.value >= 3 }.sortedByDescending { it.value }
                DiagLog.i("退场卡顿采样: 样本=$samples 空闲=$idle 热点数=${busy.size} 热点=" +
                    busy.take(3).joinToString(" | ") { "${it.value}x ${it.key}" })
            }
        }
        LaunchedEffect(pillVisible, dmVisible, channelPreviewVisible, vm.uiHidden, focusedRow, overlay) {
            val hideDelay = if (backHideAt > 0 && !pillVisible) System.currentTimeMillis() - backHideAt else -1L
            DiagLog.i("一级胶囊时序: pillVisible=$pillVisible dmVisible=$dmVisible pillAlpha=${"%.2f".format(pillAlpha)} uiAlpha=${"%.2f".format(uiAlpha)} preview=$channelPreviewVisible uiHidden=${vm.uiHidden} row=$focusedRow inLive=${focusedPkg in AerialSettings.liveAppPackages} overlay=$overlay hideDelay=${hideDelay}ms")
            // 帧级采样: 抓 pillAlpha 在翻转后 8 帧的走势, 对照弹幕按钮(内层瞬时 alpha)与胶囊
            // 谁先显帧; 若两者 alpha 曲线一致仍观感滞后, 根因在节点挂载/焦点树晚一帧, 不在动画。
            repeat(8) { f ->
                withFrameNanos { }
                DiagLog.i("一级胶囊帧: 第$f 帧 pillAlpha=${"%.2f".format(pillAlpha)} uiAlpha=${"%.2f".format(uiAlpha)} pillVisible=$pillVisible dmVisible=$dmVisible overlay=$overlay")
            }
        }
        DmControlBar(
            visible = dmVisible,
            pillVisible = pillVisible,
            retiring = homeRetiring,
            danmakuLive = homeDmSource?.isBilibiliStream == true,
            sourceUrl = homeDmSource?.url,
            sourceLiveStatus = homeDmSource?.liveStatus ?: 0,
            controlCenterOpen = overlay is Overlay.ControlCenter,
            aboveOpen = overlay is Overlay.Wallpaper || overlay is Overlay.Pin || overlay is Overlay.Kids,
            restoreWindow = restoreHold && lastOverlay is Overlay.LiveSourceMenu,
            dmToggle = dmToggleReq,
            dmSettings = dmSettingsReq,
            dmSend = dmSendReq,
            dmAutoImmersive = dmAutoImmersiveReq,
            // 合并列表后主页顶栏不再有页签分组跳转入口(关注组仅在二级直播菜单内列出)。
            showSwitch = false,
            wallpaperSoundReq = wallpaperSoundReq,
            wallpaperSoundVisible = wallpaperSoundVisible,
            menuOpen = cardMenuOpen,
            // DOWN 回当前持焦卡; 焦点在顶部条、没有卡片持焦(或旧持焦卡已被隐藏/移出)时,
            // 兜底落首排首卡 —— 否则顶部左侧壁纸声音胶囊的 down 落到 Cancel, 方向键下不来。
            downTo = focusedKey?.takeIf { k -> apps.any { it.key == k } }?.let { requester(it) }
                ?: apps.firstOrNull()?.let { requester(it.key) },
            rightNeighbor = pillRequester,
            barAlpha = pillAlpha,
            loading = liveLoadingState.value && channelPreviewVisible && kidsLock == null,
            onToast = { msg -> vm.showToast(msg) },
            trailingSlot = {
                if (!AerialSettings.largeClock && AerialSettings.clockRight) {
                    CornerClock(
                        now = now,
                        modifier = Modifier
                            .diagLayer("clock")
                            .padding(end = 14.dp)
                            .graphicsLayer {
                                alpha = 1f - (scroll.value / collapsePx * 1.6f).coerceIn(0f, 1f)
                                compositingStrategy = CompositingStrategy.ModulateAlpha
                            },
                        toSaver = { saverLike },
                        saving = vm.screensaverVisible,
                    )
                }
                // 屏保态右上角不显示控制中心胶囊(角标时钟 CornerClock 保留), 避免屏保画面上还压着可点按钮;
                // 条件摘除后胶囊不进焦点树, 退出/恢复屏保时随组合重新挂载。
                // 儿童/长辈锁定态同样摘除胶囊与壁纸声音, 焦点只落在锁屏核心交互按钮上。
                if (!vm.screensaverVisible && kidsLock == null) {
                DiagLog.i("胶囊可聚焦: grid=$gridEnabled restoreHold=$restoreHold moving=$moving initialFocus=$initialFocusDone homeRetiring=$homeRetiring dmSendOpen=$dmSendOpen pillVisible=$pillVisible")
                StatusPill(
                    now = now,
                    network = { vm.network },
                    showTime = if (dragged) pastShelf else inGrid,
                    enabled = (gridEnabled || restoreHold) && moving == null && initialFocusDone &&
                        // 直播二级菜单关闭后的恢复窗口: 唯一归还目标是直播载体卡, 胶囊不参与抢焦,
                        // 否则卡片还没放开、焦点重搜先落组合顺序最靠前的胶囊, 又被兜底拽不回来。
                        !(restoreHold && lastOverlay is Overlay.LiveSourceMenu) &&
                        // 沉浸隐藏退场段: 弹幕按钮已先失焦, 焦点重搜不能再落到胶囊上亮一下,
                        // 透明淡出期间胶囊一并退出焦点体系, 候选只剩背景卡片。
                        !homeRetiring &&
                        // 弹幕发送弹窗期: 控制中心胶囊一并退出焦点树, 避免开弹窗瞬间焦点重搜落到它身上亮一下。
                        !dmSendOpen &&
                        // 淡出收起期间同样退出焦点体系: 否则焦点重搜会落到一颗全透明的胶囊上,
                        // 用户按方向键半天没反应(看着像卡死)。
                        pillVisible,
                    focusRequester = pillRequester,
                    modifier = Modifier
                        .diagLayer("pill")
                        .focusProperties {
                            left = if (wallpaperSoundVisible) wallpaperSoundReq else dmAutoImmersiveReq
                            val key = focusedKey
                            if (key != null && apps.indexOfFirst { it.key == key } in 0 until columns) down = requester(key)
                        }
                        .graphicsLayer {
                            // 不叠 saverLike 压暗: 弹幕按钮只随 barAlpha 节奏, 这里再压一层会在一级
                            // 菜单打开时把胶囊压暗, 造成弹幕先亮、控制中心胶囊后显(问题2)。显隐统一由 barAlpha。
                            compositingStrategy = CompositingStrategy.ModulateAlpha
                        },
                    lit = overlay is Overlay.ControlCenter,
                    retiring = homeRetiring,
                    onFocused = { gained ->
                        DiagLog.i("直播菜单调试: 首页胶囊焦点 gained=$gained focusedKey=$focusedKey overlay=$overlay")
                        if (gained) {
                            if (focusedKey == null) {
                                if (apps.isNotEmpty()) focusApp(0)
                            } else {
                                pillFocused = true
                            }
                        }
                    },
                    onClick = {
                        pillFocused = true
                        vm.overlay = Overlay.ControlCenter()
                    },
                )
                }
            },
            onDmPanelChange = { dmPanelOpen = it },
            onShowSendChange = { dmSendOpen = it },
            onDmFocused = { dmFocused = it },
        )

        ControlCenter(
            visible = overlay is Overlay.ControlCenter,
            page = (overlay as? Overlay.ControlCenter)?.page ?: CcPage.Main,
            vm = vm,
            now = now,
            onOpen = { vm.overlay = Overlay.None; onOpen(it) },
            onClose = {
                vm.overlay = if (vm.ccFromLiveMenu) {
                    vm.ccFromLiveMenu = false
                    vm.pillOnMenuReturn = true
                    Overlay.LiveSourceMenu
                } else Overlay.None
            },
            warm = ccWarm,
        )

        // 儿童/长辈锁屏遮罩: 必须压在弹幕栏、二级菜单、控制中心等所有 UI 之上(声明顺序靠后=层级更高),
        // 否则加载胶囊/菜单会浮在黑遮罩之上; 密码框再盖在锁屏之上。
        LaunchedEffect(kidsLock != null) {
            lockFocused = false
            if (kidsLock != null && vm.overlay !is Overlay.Pin) vm.overlay = Overlay.None
        }
        KidsLockScreen(
            lock = kidsLock,
            pinOpen = overlay is Overlay.Pin,
            onLockFocused = { lockFocused = it },
            onParent = { right -> vm.overlay = Overlay.Pin(PinMode.Verify) { vm.overlay = Overlay.None; right() } },
            onLeave = { Restricted.suspend(); KidsWatch.poke() },
        )

        // 家长电视锁定遮罩压在儿童锁屏之上; 进入锁定时清掉浮层, 焦点归遮罩。
        LaunchedEffect(tvLocked) { if (tvLocked) vm.overlay = Overlay.None }
        // 进入儿童/长辈模式或家长锁定时, 自动退出当前直播预览(焦点迁出直播卡, 预览播放器随之退出); 解除后不自动恢复直播。
        LaunchedEffect(Restricted.active, tvLocked) {
            if (Restricted.active || tvLocked) {
                DiagLog.i("受限/锁定退出直播: kidsActive=${Restricted.active} tvLocked=$tvLocked focused=${focusedKey ?: "无"} homeBlocked=$homeBlocked")
                vm.requestLeaveLiveFocus()
            }
        }
        TvLockScreen(locked = tvLocked)

        val pin = overlay as? Overlay.Pin
        PinPad(
            visible = pin != null,
            mode = pin?.mode,
            onDone = { pin?.onDone?.invoke() },
            // 取消/返回只是退出密码框: 面板要是还垫在下面(用户是从个性化里点进来的),
            // 就回到面板, 不跟着把面板一起关掉。
            onCancel = {
                // 儿童锁屏上的验证取消就回锁屏; 其余"面板垫在下面"的情形退回面板。
                vm.overlay = if (sheetBehind && kidsLock == null) Overlay.Wallpaper else Overlay.None
            },
        )

        // 全局玻璃胶囊轻提示(和直播切换同款: 从屏底滑上来, 消失时滑下去)
        vm.globalToast?.let { msg ->
            LaunchedEffect(msg) {
                kotlinx.coroutines.delay(4000)
                vm.globalToast = null
            }
        }
        GlassToast(
            message = vm.globalToast,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
}

/**
 * 直播状态轮询：焦点在 IPTV 卡片时立即检测一次，之后每 30 秒刷新；
 * onStatusRefresh 回调或二级菜单打开时手动 +1 tick 会重置计时并立即再查一次。
 *
 * 抽成独立 composable：liveStatusTickState.value 在这里被读取，tick 变化只重组这个小节点，
 * 不带动 HomeScreen 整棵网格/时钟/背景树（Mali-G31 上 fill rate 是瓶颈，整树重组代价高）。
 */
@Composable
private fun LiveStatusPollingEffect(
    channelPreviewVisible: Boolean,
    liveStatusTickState: State<Int>,
    vm: HomeViewModel,
) {
    val tick = liveStatusTickState.value
    LaunchedEffect(channelPreviewVisible, tick, vm) {
        if (channelPreviewVisible) {
            vm.checkLiveStatuses()
            while (true) {
                delay(30_000)
                vm.checkLiveStatuses()
            }
        }
    }
}

/**
 * 10 秒无操作自动隐藏 UI：直播就绪（liveReadyState true）且无浮层、无按键时开始计时；
 * 二级菜单打开时同理自动关闭并隐藏。
 *
 * 抽成独立 composable：liveReadyState.value 在这里被读取，就绪 false→true 只重组这个小节点，
 * 不带动整棵树。其余 key（focusedPkg/overlay/uiHidden/lastKeyTime/...）本就是 HomeScreen 主 UI
 * 状态，主树本来就会因它们重组，不会新增开销。
 */
@Composable
private fun LiveUiAutoHideEffect(
    focusedPkg: String,
    overlay: Overlay,
    uiHidden: Boolean,
    onUiHiddenChange: (Boolean) -> Unit,
    lastKeyTime: Long,
    channelPreviewVisible: Boolean,
    liveMenuOpen: Boolean,
    dmPanelOpen: Boolean,
    dmSendOpen: Boolean,
    switchMenuOpen: Boolean,
    liveMoving: Boolean,
    liveReadyState: State<Boolean>,
    vm: HomeViewModel,
) {
    val liveReady = liveReadyState.value
    val autoImmersive = AerialSettings.autoImmersiveOn
    LaunchedEffect(focusedPkg, overlay, vm.uiHidden, lastKeyTime, channelPreviewVisible, liveMenuOpen, dmPanelOpen, dmSendOpen, switchMenuOpen, liveMoving, liveReady, vm, autoImmersive) {
        if (autoImmersive && channelPreviewVisible && focusedPkg in AerialSettings.liveAppPackages && overlay == Overlay.None && !vm.uiHidden && liveReady && !dmPanelOpen && !dmSendOpen && !switchMenuOpen) {
            delay(10_000)
            onUiHiddenChange(true)
        }
        // 二级菜单打开时也10秒自动隐藏（上下文菜单/移动模式/弹幕设置浮层/发弹幕弹窗/分组选择窗开启时不自动隐藏）
        if (autoImmersive && overlay is Overlay.LiveSourceMenu && !liveMenuOpen && !liveMoving && !dmPanelOpen && !dmSendOpen && !switchMenuOpen) {
            delay(10_000)
            vm.overlay = Overlay.None
            onUiHiddenChange(true)
        }
    }
}

