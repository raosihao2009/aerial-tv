package app.orchard.tv.ui.home

import android.content.ComponentName
import android.view.KeyEvent as NativeKeyEvent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateIntOffsetAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.focusable
import androidx.compose.foundation.clickable
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.orchard.tv.LiveSource
import app.orchard.tv.R
import app.orchard.tv.apps.AppEntry
import app.orchard.tv.apps.TileArtFactory
import app.orchard.tv.apps.danmaku.DanmakuApi
import app.orchard.tv.settings.AerialSettings
import app.orchard.tv.apps.LiveQualityOptions
import app.orchard.tv.system.DiagLog
import app.orchard.tv.system.Sounds
import app.orchard.tv.ui.components.GlassToast
import app.orchard.tv.ui.components.Pressable
import app.orchard.tv.ui.components.bubbleGlass
import app.orchard.tv.ui.components.liquidGlass
import app.orchard.tv.ui.control.SliderRow
import app.orchard.tv.ui.theme.Motion
import app.orchard.tv.wallpaper.Wallpapers
import app.orchard.tv.ui.theme.Glyph
import app.orchard.tv.ui.theme.GlyphIcon
import app.orchard.tv.ui.theme.Palette
import app.orchard.tv.ui.theme.Type
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.IntSize

/** 焦点缩放的演出时长: 菜单在这之后才开始淡入 */

internal val liveColors = listOf(
    Pair(0xFFD32F2F.toInt(), 0xFF8E0000.toInt()),
    Pair(0xFF1976D2.toInt(), 0xFF0D47A1.toInt()),
    Pair(0xFF388E3C.toInt(), 0xFF1B5E20.toInt()),
    Pair(0xFFF57C00.toInt(), 0xFFE65100.toInt()),
    Pair(0xFF7B1FA2.toInt(), 0xFF4A148C.toInt()),
    Pair(0xFF00796B.toInt(), 0xFF004D40.toInt()),
)

internal fun liveSourceIconResId(source: LiveSource): Int? = when (source.id) {
    "preset_0" -> app.orchard.tv.R.drawable.live_cctv
    "preset_1" -> app.orchard.tv.R.drawable.live_yangshipin
    "preset_2" -> app.orchard.tv.R.drawable.live_cctvkuikan
    "preset_3" -> app.orchard.tv.R.drawable.live_kuikan
    "preset_4" -> app.orchard.tv.R.drawable.live_dongfangmingzhu
    "preset_5" -> app.orchard.tv.R.drawable.live_dengzi
    else -> null
}

private fun liveSourceAppEntry(source: LiveSource, ctx: android.content.Context): AppEntry {
    val (top, bottom) = liveColors[source.colorIndex % liveColors.size]
    val resId = liveSourceIconResId(source)
    val art = if (resId != null) {
        val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = 2 }
        val bmp = android.graphics.BitmapFactory.decodeResource(ctx.resources, resId, opts)
        runCatching { TileArtFactory.bitmapTileFromBitmap(ctx, bmp, top, bottom, null, 0) }.getOrNull()
            ?: TileArtFactory.glyphTile(top, bottom, Glyph.Play)
    } else {
        TileArtFactory.glyphTile(top, bottom, Glyph.Play)
    }
    return AppEntry(
        packageName = "live_${source.id}",
        label = source.name,
        component = ComponentName("app.orchard.tv", "app.orchard.tv.MainActivity"),
        leanback = true,
        removable = !source.isPreset,
        art = art,
    )
}

private enum class LiveMenuPage { Main, Quality }

@Composable
fun LiveSourceMenu(
    visible: Boolean,
    sources: List<LiveSource>,
    currentId: String,
    onSelect: (String) -> Unit,
    onMove: (Int, Int) -> Unit,
    onHide: (String) -> Unit,
    onDelete: (String) -> Unit,
    onPickQuality: (String, Int) -> Unit = { _, _ -> },
    onDismiss: () -> Unit,
    onMenuOpenChange: (Boolean) -> Unit = {},
    onDmPanelChange: (Boolean) -> Unit = {},
    onShowSendChange: (Boolean) -> Unit = {},
    onMovingChange: (Boolean) -> Unit = {},
    /** 一级菜单焦点停在第一排直播预览卡上: 此时顶部同样挂弹幕三按钮, 与控制中心按钮同显隐。 */
    homeDmBarVisible: Boolean = false,
    onOpenControlCenter: () -> Unit = {},
    controlCenterOpen: Boolean = false,
    /**
     * 上面盖着个性化面板、家长密码或儿童/长辈模式: 菜单只是被盖住, 不是在"关菜单"。
     * 这些浮层盖上来的时候不能点亮任何一张卡 —— 它们和"从卡片打开"的浮层不是一回事,
     * 最后停留的那张直播卡一直被按选中尺寸画, 半透明面板后面就是"卡片放大了"。
     */
    aboveOpen: Boolean = false,
    /**
     * 这次打开是从控制中心退回来的(用户是点这颗胶囊进去的)。组合期就读到, 所以回到菜单的
     * 第一帧卡片就已经不可聚焦 —— 不留"先让卡片抢到焦点、再挪给胶囊"的窗口。
     */
    startOnPill: Boolean = false,
    /** 胶囊拿到焦点(或已放弃)之后回调, 用来清掉上面那个标记。 */
    onStartOnPillDone: () -> Unit = {},
    // 全局磨砂胶囊轻提示(4 秒自动消失), 和直播切换提示同款
    onGlobalToast: (String) -> Unit = {},
    /**
     * 锁定主页时返回 true(顺带提示在哪解锁), 于是长按/菜单键不再打开卡片上下文菜单 ——
     * 否则一级菜单锁了、直播菜单里照样能移动/隐藏/删除卡片。
     */
    onHomeLocked: () -> Boolean = { false },
    // 取值函数: 网络状态每 5 秒刷新, 在这里直接读值会让整棵菜单重组。
    network: () -> app.orchard.tv.system.NetworkStatus = { app.orchard.tv.system.NetworkStatus() },
) {
    var focusedId by remember { mutableStateOf(currentId) }
    // 按钮真的拿到焦点没有: 请求可能落在"canFocus 还没打开"的那一帧, 得能验到。
    var pillHasFocus by remember { mutableStateOf(false) }
    var menuForId by remember { mutableStateOf<String?>(null) }
    var movingId by remember { mutableStateOf<String?>(null) }
    var menuPage by remember { mutableStateOf(LiveMenuPage.Main) }
    var bannerMsg by remember { mutableStateOf<String?>(null) }
    // 弹幕常驻区(直播菜单网格屏顶部): 作用于当前预览源; 仅 B 站流显示入口。
    val currentSource = sources.find { it.id == currentId }
    val danmakuLive = currentSource?.isBilibiliStream == true
    var dmRoomId by remember(currentId) { mutableStateOf<Long?>(null) }
    var dmPanelOpen by remember { mutableStateOf(false) }
    var showSend by remember { mutableStateOf(false) }
    // 设置窗气泡尾巴指向「弹幕设置」胶囊中心: root 坐标差值换算成相对窗口左缘的 Dp。
    val dmSettingsCenter = remember { mutableStateOf(0f) }
    val dmPanelLeft = remember { mutableStateOf(0f) }
    val dmToggleReq = remember { FocusRequester() }
    val dmSettingsReq = remember { FocusRequester() }
    val dmSendReq = remember { FocusRequester() }
    val dmPanelFirst = remember { FocusRequester() }
    LaunchedEffect(currentId, currentSource?.url) {
        dmRoomId = withContext(Dispatchers.IO) { DanmakuApi.resolveRoomId(currentSource?.url) }
    }
    var ignoreMenuKeyUp by remember { mutableStateOf(true) }
    LaunchedEffect(bannerMsg) {
        // 4 秒: 这条要读两个专名(「源名」+「在看的源名」), 2.5 秒读不完, 和预览胶囊统一。
        if (bannerMsg != null) { kotlinx.coroutines.delay(4000); bannerMsg = null }
    }
    LaunchedEffect(visible) {
        if (visible) ignoreMenuKeyUp = true
    }
    LaunchedEffect(menuForId) { onMenuOpenChange(menuForId != null) }
    LaunchedEffect(movingId) { onMovingChange(movingId != null) }
    // 二级菜单关闭时, 清掉上下文菜单和移动状态(无论什么原因关闭)
    LaunchedEffect(visible) {
        if (!visible) {
            menuForId = null
            movingId = null
            menuPage = LiveMenuPage.Main
            dmPanelOpen = false
            showSend = false
        }
    }
    // 退出弹幕设置窗口后, 焦点回到「弹幕设置」胶囊; 开启态上报上级, 期间二级菜单不定时关闭。
    LaunchedEffect(dmPanelOpen) {
        onDmPanelChange(dmPanelOpen)
        if (!dmPanelOpen && visible) runCatching { dmSettingsReq.requestFocus() }
    }
    // 发弹幕弹窗开启态上报上级: 期间二级菜单不定时自动收起。
    LaunchedEffect(showSend) { onShowSendChange(showSend) }
    val requesters = remember { HashMap<String, FocusRequester>() }
    fun requester(id: String) = requesters.getOrPut(id) { FocusRequester() }
    // 上下文菜单关闭后焦点行为对齐一级菜单
    var lastMenuId by remember { mutableStateOf<String?>(null) }
    var hiddenIndex by remember { mutableStateOf(-1) }
    // 画质子菜单选完档位后: 先把焦点还给卡片, 再关整个浮层。直接在选档时关浮层会把
    // LiveSourceMenu 的组件连同卡片一起撤掉, 焦点无处可落 -> 被 Compose 搜索到右上角
    // 控制中心按钮(实测).
    var dismissAfterFocus by remember { mutableStateOf(false) }
    LaunchedEffect(menuForId) {
        if (menuForId != null) {
            menuPage = LiveMenuPage.Main
            lastMenuId = menuForId
        } else if (lastMenuId != null) {
            val gone = !sources.any { it.id == lastMenuId }
            if (gone) {
                // 被隐藏了: 等一帧让列表更新, 然后聚焦相邻可见源
                androidx.compose.runtime.withFrameNanos { }
                // 用隐藏前记录的索引找相邻项: 被隐藏项移除后, 它的位置由后面的项补位
                val fallbackId = sources.getOrNull(hiddenIndex)?.id
                    ?: sources.getOrNull(hiddenIndex - 1)?.id
                    ?: sources.firstOrNull()?.id
                if (fallbackId != null) {
                    focusedId = fallbackId
                    runCatching { requester(fallbackId).requestFocus() }
                }
            } else {
                // 菜单关闭但没隐藏: 立即把焦点拉回卡片, 抢在Compose自动落焦点到pill之前
                val id = lastMenuId
                if (id != null) {
                    focusedId = id
                    runCatching { requester(id).requestFocus() }
                }
            }
            lastMenuId = null
            hiddenIndex = -1
            if (dismissAfterFocus) {
                dismissAfterFocus = false
                // 等这张卡片真的拿到焦点、并且这一帧画出去, 再撤浮层
                androidx.compose.runtime.withFrameNanos { }
                onDismiss()
            }
        }
    }
    val density = LocalDensity.current

    // CC关闭返回时聚焦pill(和一级菜单一致)
    val pillFocus = remember { FocusRequester() }
    // 刚打开时pill临时不可聚焦, 让焦点自然落到直播卡片上, 避免从右上角跳转的动画
    // 初始值true: 组件首次组合时justOpened就为true, 只有当前直播卡片可聚焦
    var justOpened by remember { mutableStateOf(true) }

    // 移动时焦点跟随
    LaunchedEffect(movingId, sources) {
        movingId?.let { runCatching { requester(it).requestFocus() } }
    }

    val context = androidx.compose.ui.platform.LocalContext.current
    // 完全对齐一级书架 HomeScreen.GridMetrics 的几何参数
    val columns = AerialSettings.homeColumns
    val plate = AerialSettings.homePlate
    val oneRow = AerialSettings.oneRowHome
    val peek = AerialSettings.peekNextRow
    // gridGap: 4→34dp, 5→28dp, 6→24dp (和一级菜单一致)
    val gridGap = when (columns) { 4 -> 34.dp; 6 -> 24.dp; else -> 28.dp }
    val gridMargin = 56.dp
    val pitchYExtra = 50.dp
    val basePad = if (plate) 50.dp else 70.dp
    val showAllNames = AerialSettings.showAllNames

    // 打开量: 0=完全收起, 1=完全展开。用它驱动屏保那一套动作
    // (卡片逐列错峰下沉淡出 + 时钟缩小 + 底板退场)。
    // 淡入要等焦点缩放演完(showing), 淡出则立刻开始 —— 关闭时一定有线性的退场动画。
    var showing by remember { mutableStateOf(false) }
    val alpha by androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (visible && showing) 1f else 0f,
        animationSpec = androidx.compose.animation.core.tween(500, easing = Motion.EaseInOut),
        label = "liveMenuAlpha",
    )
    val transitionDone = alpha >= 0.99f

    // 焦点时机:
    // - 打开: 先把焦点放到当前直播卡片上, 等它的缩放演完(showing 之前菜单还没淡入, 全不可见),
    //   再淡入 —— 看不到卡片放大。justOpened 让除当前卡片外的节点(含右上角控制中心)不可聚焦。
    // - 关闭: 淡出全程保持焦点和选中尺寸不变, 菜单完全看不见之后才把焦点挪走 —— 看不到缩小。
    // 只要菜单被控制中心盖过一次, 回来时焦点就该停在右上角那颗按钮上: 用户就是从那儿
    // 按进控制中心的, 退回来却落回某张卡片, 一路往回都得重走方向键。
    var returnToPill by remember { mutableStateOf(startOnPill) }
    // 这次菜单打开期间, 控制中心有没有盖上来过。盖过就一定"回来先落按钮"。
    // 不能只看外部那个一次性标记: 它很快会被清掉, 清掉的那一帧效果重启, 就掉回
    // "正常打开菜单"那条分支, 焦点又被当前直播卡片接走 —— 这正是
    // "从控制中心回来, 焦点直接落到正在播放的卡片上"的来源。
    var ccWasOpen by remember { mutableStateOf(false) }
    // 本次"打开"那一套演出做过没有。只认 visible 由假变真的第一次, 之后重新组合不再重跑。
    var openDone by remember { mutableStateOf(false) }
    LaunchedEffect(controlCenterOpen) { if (controlCenterOpen) ccWasOpen = true }
    val returning = visible && !controlCenterOpen && (startOnPill || ccWasOpen)
    // 组合期就定下来: 回来那一帧卡片已经不可聚焦、按钮已经可以拿焦点,
    // 不留"谁都不能聚焦"的空窗, 也不给 Compose 自己那遍焦点搜索找到卡片的机会。
    if (returning) {
        returnToPill = true
        justOpened = false
    }
    // 这一小段卡片全部不可聚焦, 整个菜单里只有胶囊能拿焦点; 不做逐帧循环抢。
    LaunchedEffect(visible, returning, controlCenterOpen) {
        when {
            !visible -> {
                // 立刻开始淡出(animateFloatAsState 自己会演 500ms)。这里不再 clearFocus:
                // 焦点在关闭那一刻已经由 HomeScreen 恢复到原卡/胶囊; 淡出结束再强制清焦点,
                // 会把已落位的卡片打掉, owner 失效重搜后焦点落到组合顺序最靠前的胶囊上。
                showing = false
                snapshotFlow { alpha }.first { it <= 0.01f }
                justOpened = true
                returnToPill = false
                // 因为控制中心盖上来而退场的, 要记住"这次被它盖过", 关掉之后焦点才回按钮;
                // 真正关菜单回桌面才清掉这个记忆。
                if (!controlCenterOpen) ccWasOpen = false
                openDone = false
            }
            controlCenterOpen -> {
                // 控制中心盖在菜单上: 菜单保持展开、卡片冻结, 焦点归控制中心, 这里什么都不动。
                showing = true
            }
            returning -> {
                // 从控制中心回来: 只把焦点交给按钮, 一次, 不循环, 也不点任何卡片。
                showing = true
                androidx.compose.runtime.withFrameNanos { }
                runCatching { pillFocus.requestFocus() }
                val got = pillHasFocus ||
                    kotlinx.coroutines.withTimeoutOrNull(600) { snapshotFlow { pillHasFocus }.first { it } } != null
                app.orchard.tv.system.DiagLog.i(
                    "控制中心调试: 回菜单焦点->胶囊 成功=$got 卡片可聚焦=${!returnToPill}",
                )
                returnToPill = false
                ccWasOpen = false
                openDone = true
                onStartOnPillDone()
            }
            !openDone -> {
                // 正常打开菜单: 一律落在当前直播卡片上。
                focusedId = currentId
                justOpened = true
                repeat(2) { androidx.compose.runtime.withFrameNanos { } }
                runCatching { requester(currentId).requestFocus() }
                showing = true
                snapshotFlow { alpha }.first { it >= 0.99f }
                justOpened = false
                returnToPill = false
                openDone = true
            }
            else -> Unit
        }
    }

    androidx.compose.foundation.layout.BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            // 不再整层做透明度: 卡片逐列错峰下沉淡出、时钟缩小、底板退场, 和屏保/一级同一套
            .onPreviewKeyEvent { e ->
                if (!visible || controlCenterOpen) return@onPreviewKeyEvent false
                if (e.nativeKeyEvent.keyCode == NativeKeyEvent.KEYCODE_HOME && e.type == KeyEventType.KeyDown) {
                    if (menuForId != null) menuForId = null
                    if (movingId != null) movingId = null
                    onDismiss()
                    return@onPreviewKeyEvent true
                }
                false
            }
    ) {
        val screenW = maxWidth
        val screenH = maxHeight
        val tileW = (screenW - gridMargin * 2 - gridGap * (columns - 1)) / columns
        val tileH = tileW * 9f / 16f
        val pitchY = tileH + pitchYExtra

        Box(
            modifier = Modifier
                .fillMaxSize()
                .onPreviewKeyEvent { e ->
                    if (!visible) return@onPreviewKeyEvent false
                    if (e.type == KeyEventType.KeyDown && e.nativeKeyEvent.keyCode != NativeKeyEvent.KEYCODE_DPAD_UP) {
                    }
                    // 任何方向键/确认键后才允许菜单键呼出上下文菜单
                    if (e.nativeKeyEvent.keyCode == NativeKeyEvent.KEYCODE_DPAD_UP ||
                        e.nativeKeyEvent.keyCode == NativeKeyEvent.KEYCODE_DPAD_DOWN ||
                        e.nativeKeyEvent.keyCode == NativeKeyEvent.KEYCODE_DPAD_LEFT ||
                        e.nativeKeyEvent.keyCode == NativeKeyEvent.KEYCODE_DPAD_RIGHT ||
                        e.nativeKeyEvent.keyCode == NativeKeyEvent.KEYCODE_DPAD_CENTER) {
                        ignoreMenuKeyUp = false
                    }
                    // UP键在第一行时聚焦pill
                    if (e.nativeKeyEvent.keyCode == NativeKeyEvent.KEYCODE_DPAD_UP && e.type == KeyEventType.KeyDown) {
                        val fi = sources.indexOfFirst { it.id == focusedId }
                        val isTopRow = fi >= 0 && fi < columns
                        if (isTopRow && menuForId == null && movingId == null && !dmPanelOpen) {
                            runCatching { pillFocus.requestFocus() }
                            return@onPreviewKeyEvent true
                        }
                    }
                    if (e.nativeKeyEvent.keyCode == NativeKeyEvent.KEYCODE_MENU && e.type == KeyEventType.KeyUp && menuForId == null && movingId == null && !dmPanelOpen && !ignoreMenuKeyUp) {
                        requester(focusedId).requestFocus()
                        // 锁定主页时, 菜单键也不再开卡片上下文菜单(同长按)
                        if (!onHomeLocked()) sources.find { it.id == focusedId }?.let { menuForId = it.id }
                        true
                    } else if (e.nativeKeyEvent.keyCode == NativeKeyEvent.KEYCODE_BACK && e.type == KeyEventType.KeyUp) {
                        when {
                            dmPanelOpen -> { dmPanelOpen = false; true }
                            menuForId != null && menuPage != LiveMenuPage.Main -> {
                                menuPage = LiveMenuPage.Main
                                true
                            }
                            menuForId != null -> {
                                menuForId = null
                                true
                            }
                            movingId != null -> { movingId = null; true }
                            else -> false
                        }
                    } else if (movingId != null) {
                        val from = sources.indexOfFirst { it.id == movingId }
                        when {
                            e.nativeKeyEvent.keyCode == NativeKeyEvent.KEYCODE_DPAD_LEFT && e.type == KeyEventType.KeyDown && from > 0 -> {
                                onMove(from, from - 1); true
                            }
                            e.nativeKeyEvent.keyCode == NativeKeyEvent.KEYCODE_DPAD_RIGHT && e.type == KeyEventType.KeyDown && from < sources.size - 1 -> {
                                onMove(from, from + 1); true
                            }
                            e.nativeKeyEvent.keyCode == NativeKeyEvent.KEYCODE_DPAD_UP && e.type == KeyEventType.KeyDown && from >= columns -> {
                                onMove(from, from - columns); true
                            }
                            e.nativeKeyEvent.keyCode == NativeKeyEvent.KEYCODE_DPAD_DOWN && e.type == KeyEventType.KeyDown && from < sources.size - 1 -> {
                                val target = minOf(from + columns, sources.size - 1)
                                if (target != from) onMove(from, target); true
                            }
                            e.nativeKeyEvent.keyCode == NativeKeyEvent.KEYCODE_DPAD_CENTER && e.type == KeyEventType.KeyUp -> {
                                movingId = null; true
                            }
                            else -> true
                        }
                    } else false
                },
        ) {
            // 时钟（照搬一级菜单三种形态）
            val clockRight = AerialSettings.clockRight
            if (AerialSettings.largeClock) {
                ShelfClock(
                    now = java.time.LocalDateTime.now(),
                    alignEnd = clockRight,
                    modifier = Modifier
                        .align(if (clockRight) Alignment.TopEnd else Alignment.TopStart)
                        .padding(horizontal = 56.dp)
                        .padding(top = 80.dp),
                    // 和屏保过渡一样: 收起时缩回角落小钟
                    toSaver = { 1f - alpha },
                )
            } else if (!clockRight) {
                CornerClock(
                    now = java.time.LocalDateTime.now(),
                    modifier = Modifier.align(Alignment.TopStart).padding(start = 56.dp, top = 28.dp),
                    toSaver = { 1f - alpha },
                )
            }
            // 顶部行: 弹幕常驻胶囊(仅 B 站流) + 控制中心 StatusPill
            Row(
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 28.dp, end = 42.dp)
                    .graphicsLayer {
                        this.alpha = when {
                            controlCenterOpen -> 0f
                            visible -> alpha
                            homeDmBarVisible -> 1f
                            else -> 0f
                        }
                    },
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if ((visible || homeDmBarVisible) && danmakuLive) {
                    DmPill(
                        glyph = Glyph.Switches,
                        label = "弹幕",
                        trailing = if (AerialSettings.danmakuOn) "开" else "关",
                        focusRequester = dmToggleReq,
                        right = dmSettingsReq,
                        down = requester(focusedId),
                        enabled = !dmPanelOpen,
                        onClick = { AerialSettings.chooseDanmakuOn(!AerialSettings.danmakuOn) },
                    )
                    Box(
                        Modifier.onGloballyPositioned {
                            dmSettingsCenter.value = it.positionInRoot().x + it.size.width / 2f
                        },
                    ) {
                        DmPill(
                            glyph = Glyph.Sliders,
                            label = "弹幕设置",
                            focusRequester = dmSettingsReq,
                            left = dmToggleReq,
                            right = dmSendReq,
                            down = requester(focusedId),
                            enabled = !dmPanelOpen,
                            lit = dmPanelOpen,
                            onClick = { dmPanelOpen = true },
                        )
                    }
                    DmPill(
                        glyph = Glyph.Pencil,
                        label = "发弹幕",
                        focusRequester = dmSendReq,
                        left = dmSettingsReq,
                        right = pillFocus,
                        down = requester(focusedId),
                        enabled = !dmPanelOpen,
                        onClick = { if (dmRoomId != null) showSend = true },
                    )
                }
                if (visible) {
                    StatusPill(
                        now = java.time.LocalDateTime.now(),
                        network = network,
                        showTime = false,
                        enabled = menuForId == null && movingId == null && !dmPanelOpen && !controlCenterOpen && !justOpened,
                        focusRequester = pillFocus,
                        onFocused = { pillHasFocus = it },
                        onClick = { onOpenControlCenter() },
                        modifier = Modifier.focusProperties {
                            up = FocusRequester.Cancel
                            right = FocusRequester.Cancel
                            left = if (danmakuLive) dmSendReq else requester(focusedId)
                            down = requester(focusedId)
                        },
                    )
                }
            }
            // 绝对定位每个卡片，带位置动画（完全照搬一级菜单 GridMetrics）
            // 行Y坐标逻辑（对齐 HomeScreen.topRowY）:
            //   双排: 底行贴 baseline, 上行 = 底行 - pitchY
            //   单排+露出: 主行上抬12dp, 次行露12dp边; 焦点到次排时上抬两行全可见
            //   单排+不露出: 主行贴baseline, 次行在屏幕外; 焦点到次排时上抬两行全可见
            val numRows = (sources.size + columns - 1) / columns
            val focusedIndex = remember(sources, focusedId) { sources.indexOfFirst { it.id == focusedId }.coerceAtLeast(0) }
            val focusedRow = focusedIndex / columns
            // 双排: 焦点行贴底, 上一行在上方, 无peek。
            // 卡片布局是"双排"时, 焦点在第一排也要把两排都显示出来(和一级菜单的双排一致),
            // 所以底行按第二排算, 第一排落在它上面一格。
            var bottomRow = focusedRow
            if (!AerialSettings.oneRowHome && bottomRow < 1) bottomRow = 1
            if (bottomRow >= numRows) bottomRow = numRows - 1
            // 和一级菜单 topRowY 同一个算法, 逐支对上:
            //   有底板+露一排: screenH - pitchY - 12 - 28
            //   有底板:        screenH - tileH - 50 - 28
            //   没底板+露一排: screenH - pitchY - 12
            //   没底板:        screenH - tileH - 70
            // 只要开了"下一排", 行位就固定用"露一排"那一支; 焦点在最后一排时下面没有可露的排,
            // 但位置不能因此下移(否则底板会比露出时低一点点)
            val peeking = AerialSettings.peekNextRow
            val hasBelow = AerialSettings.peekNextRow && bottomRow + 1 < numRows
            val baseY = remember(screenH, tileH, pitchY, peeking, AerialSettings.homePlate) {
                when {
                    AerialSettings.homePlate && peeking -> screenH - pitchY - 40.dp
                    AerialSettings.homePlate -> screenH - tileH - 78.dp
                    peeking -> screenH - pitchY - 12.dp
                    else -> screenH - tileH - 70.dp
                }
            }
            val pitchYVal = remember(tileH) { pitchY }
            // 下面那一排: 露出时让它的上沿停在屏幕底边上方 12dp, 不露出时正好压在屏幕外
            val nextTop = if (hasBelow) screenH - 12.dp else screenH
            val nextOffset = nextTop - (baseY + pitchYVal)
            fun rowY(rowFromTop: Int): Dp = baseY + pitchYVal * (rowFromTop - bottomRow) +
                if (rowFromTop > bottomRow) nextOffset else 0.dp
            // 玻璃底板：照搬一级菜单书架底板，铺在当前可见的直播卡片行下面(小屏是两行)
            if (AerialSettings.homePlate && sources.isNotEmpty()) {
                val plateFirstRow = (bottomRow - 1).coerceAtLeast(0)
                val plateTop = rowY(plateFirstRow) - 20.dp
                // 名字画在底板上: 高度 = 卡片 + 名字那一段, 和一级菜单同一套 (PlatePadV + PlateNameRoom)
                val plateHeight = rowY(bottomRow) + tileH + 20.dp + 28.dp - plateTop
                val plateY by animateDpAsState(
                    plateTop,
                    spring(dampingRatio = 0.9f, stiffness = Spring.StiffnessHigh),
                    label = "livePlateY",
                )
                val plateW = tileW * columns + gridGap * (columns - 1) + 52.dp
                val plateX = gridMargin - 26.dp
                // 和一级菜单的 bakeLivePlate 完全同一套参数, 只把"壁纸那层的颜色"换成中性灰;
                // 但这里用矢量方式画(不烘焙成图), 首排/双排高度变化时 32dp 圆角永远不变形。
                //   磨砂: 灰 55% (FILM_FROST)
                //   烟灰: argb(72,0,0,0) (FILM_SMOKE)
                //   圆角: 32dp (PlateCorner), 描边 1.2dp (glassEdge 的 rim)
                //   顶部光泽: 白 10% -> 中段 0 (glassEdge 的 sheen)
                //   亮边: 白 55% -> 10% -> 6% -> 30% 的横向渐变 (glassEdge 的 rim)
                val greyLevel = remember(Wallpapers.backdrop) { frostGreyLevel() }
                Box(
                    Modifier
                        .offset(x = plateX, y = plateY)
                        .width(plateW)
                        .height(plateHeight)
                        .graphicsLayer { this.alpha = alpha }
                        .drawBehind {
                            val corner = 32.dp.toPx()
                            val rim = 1.2.dp.toPx()
                            // 磨砂灰(和一级 plateTinted 之后的平均亮度一致) 55%
                            drawRoundRect(
                                Color(greyLevel, greyLevel, greyLevel).copy(alpha = 0.55f),
                                cornerRadius = CornerRadius(corner),
                            )
                            // 烟灰压暗
                            drawRoundRect(Color(0x48000000), cornerRadius = CornerRadius(corner))
                            // 顶部那道光泽, 到中间淡没
                            drawRoundRect(
                                brush = androidx.compose.ui.graphics.Brush.verticalGradient(
                                    0f to Color(0x1AFFFFFF),
                                    0.5f to Color(0x00FFFFFF),
                                    startY = 0f,
                                    endY = size.height,
                                ),
                                cornerRadius = CornerRadius(corner),
                            )
                            // 一圈亮边: 左上最亮, 往下和往右变淡, 末角再抬起来
                            drawRoundRect(
                                brush = androidx.compose.ui.graphics.Brush.horizontalGradient(
                                    0f to Color(0x8CFFFFFF),
                                    0.35f to Color(0x1AFFFFFF),
                                    0.7f to Color(0x0FFFFFFF),
                                    1f to Color(0x4DFFFFFF),
                                ),
                                topLeft = androidx.compose.ui.geometry.Offset(rim / 2, rim / 2),
                                size = androidx.compose.ui.geometry.Size(
                                    size.width - rim,
                                    size.height - rim,
                                ),
                                cornerRadius = CornerRadius(corner - rim / 2),
                                style = androidx.compose.ui.graphics.drawscope.Stroke(rim),
                            )
                        }
                )
            }
            sources.forEachIndexed { index, source ->
                val rowFromTop = index / columns
                val shifted = rowFromTop - bottomRow
                androidx.compose.runtime.key(source.id) {
                val fallback = remember(source.id, source.name) { liveSourceAppEntry(source, context) }
                // 异步解码bitmap, 状态标签变化时只重画标签不重新解码
                val baseBmpState = androidx.compose.runtime.produceState<android.graphics.Bitmap?>(
                    initialValue = null, source.id, source.iconTs
                ) {
                    value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        val customFile = app.orchard.tv.apps.LiveAvatar.resolve(context, source.id)
                        if (customFile != null) {
                            runCatching { android.graphics.BitmapFactory.decodeFile(customFile.absolutePath) }.getOrNull()
                        } else {
                            val resId = liveSourceIconResId(source)
                            if (resId != null) {
                                // 预设源图标较大, 压缩到合适尺寸避免OOM但保持清晰
                                val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = 2 }
                                runCatching { android.graphics.BitmapFactory.decodeResource(context.resources, resId, opts) }.getOrNull()
                            } else null
                        }
                    }
                }
                val artState = androidx.compose.runtime.produceState<app.orchard.tv.apps.TileArt?>(
                    initialValue = fallback.art, baseBmpState.value, source.liveStatus, source.id == currentId
                ) {
                    val statusText = when {
                        source.liveStatus == 2 -> "未开播"
                        source.id == currentId -> "直播中"
                        source.liveStatus == 1 -> "已开播"
                        else -> null
                    }
                    val statusColor = when {
                        source.liveStatus == 2 -> 0xFFFF3B30.toInt()
                        source.id == currentId -> 0xFF007AFF.toInt()
                        source.liveStatus == 1 -> 0xFF34C759.toInt()
                        else -> 0
                    }
                    value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                        val (top, bottom) = liveColors[source.colorIndex % liveColors.size]
                        runCatching { TileArtFactory.bitmapTileFromBitmap(context, baseBmpState.value, top, bottom, statusText, statusColor) }.getOrNull() ?: fallback.art
                    }
                }
                val app = remember(fallback, artState.value) { fallback.copy(art = artState.value ?: fallback.art) }
                // 标准行优先换行：第一排在最上，后续行向屏幕底部叠。
                val colIndex = index % columns
                val rowFromTop = index / columns
                val xPx = with(density) { (gridMargin + (tileW + gridGap) * colIndex).roundToPx() }
                val yPx = with(density) { rowY(rowFromTop).roundToPx() }
                // 用graphicsLayer做位移动画，避免每帧触发布局(relayout)，当贝H5低GPU友好
                val animX by androidx.compose.animation.core.animateIntAsState(
                    xPx, spring(dampingRatio = 0.9f, stiffness = Spring.StiffnessHigh), label = "slotX")
                val animY by androidx.compose.animation.core.animateIntAsState(
                    yPx, spring(dampingRatio = 0.9f, stiffness = Spring.StiffnessHigh), label = "slotY")
                // 屏保那一套: 从左到右逐列错峰, 每列下沉 18dp 并淡出
                val cardFade = ((1f - alpha - 0.05f * colIndex) / 0.6f).coerceIn(0f, 1f)
                val isFirstCol = colIndex == 0
                val isLastCol = colIndex == columns - 1 || index == sources.size - 1
                val isLastRow = rowFromTop == (sources.size - 1) / columns && index >= sources.size - 1 - columns
                Box(modifier = Modifier
                    // 布局定位: 焦点搜索按布局 bounds 找相邻卡。graphicsLayer 只做动画位移、不参与
                    // 布局; 之前所有卡片 bounds 都叠在原点, 方向键几何搜索会跳过中间那张
                    // (实测 preset_1 按右键落到 preset_3, 跳过 preset_2)。
                    .offset { IntOffset(xPx, yPx) }
                    .graphicsLayer {
                        translationX = (animX - xPx).toFloat()
                        translationY = (animY - yPx).toFloat() + cardFade * 18.dp.toPx()
                    }
                    .focusProperties {
                        if (isFirstCol) left = FocusRequester.Cancel
                        if (isLastCol) right = FocusRequester.Cancel
                        if (isLastRow) down = FocusRequester.Cancel
                    }
                ) {
                    AppTile(
                        app = app,
                        width = tileW,
                        height = tileH,
                        focusRequester = requester(source.id),
                        // justOpened期间只有当前直播卡片可聚焦, 其他卡片disabled, 让Compose自动聚焦到它
                        // 淡出期间(visible 已经变 false 但还看得见)必须保持可聚焦,
                        // 否则焦点在这一刻被放掉, 淡出的同时也看得见卡片缩小
                        enabled = menuForId == null && !dmPanelOpen && (visible || alpha > 0.02f) && !controlCenterOpen &&
                            !returnToPill && (!justOpened || source.id == currentId),
                        moving = movingId == source.id,
                        onFocused = { focusedId = source.id; Sounds.focusMoved() },
                        // 和一级菜单一样: 当前选中的卡片从第一帧就是选中尺寸, 焦点落上去不演缩放。
                        // 只在菜单淡入的那一段按选中尺寸画; 淡入结束后交还给真实焦点,
                        // 否则焦点跑到控制中心按钮上时这张卡片还一直保持放大。
                        // 上下文菜单(menuForId)打开期间, 被点开的那张卡被禁用、真实焦点丢失,
                        // 这里继续把它算作选中, 否则菜单一弹出卡片就缩回(和一级 AppMenu 对齐)。
                        // 不可见/淡出/回胶囊等退出时刻不再借预选抬选中尺寸: 那会让当前源卡在
                        // 冷启动、关菜单、退回菜单那一帧凭空放大(实测只亮当前源那张卡)。退出时的
                        // 尺寸过渡由 snapScale 直接跳变兜底, 不在预选里保持放大。
                        // 被控制中心盖住不算"关菜单": 那时候菜单只是淡出, 焦点已经在上面的
                        // 胶囊上, 再把最后停留的那张卡按选中尺寸画, 就是"打开控制中心瞬间
                        // 二级菜单里那张直播卡变大(白框和名字一起亮)"。而且 snapScale 让这一下
                        // 是瞬间跳到位, 更显眼。
                        // 两道总闸: 菜单不可见(冷启动/已关闭/正在淡出)一律不预选; 焦点停在
                        // 右上角胶囊上时(从控制中心退回、回胶囊那一段)也不在任何卡上, 同样不预选。
                        // 不能用 returning/ccWasOpen 做闸门: 那两个一次性标记被 effect 清掉之后
                        // returning 会提前变回 false, 闸门松开, 退回那一帧当前源卡又被抬亮。
                        // alpha<0.99 只在正常打开菜单的淡入段才该成立, 淡出/退回段方向相反。
                        preFocus = visible && !pillHasFocus && !aboveOpen && !controlCenterOpen &&
                            source.id == focusedId && (alpha < 0.99f || menuForId == source.id),
                        // 控制中心/面板盖住期间, 卡片外观冻结在打开前那一帧: 不再有任何尺寸跳变。
                        // 关闭菜单的淡出过程同样保持住选中尺寸: 焦点被恢复走之后卡片不该先缩回,
                        // 而是维持放大态跟着菜单一起淡出(退场帧尺寸跳变另由 snapScale 兜底)。
                        holdLook = controlCenterOpen || aboveOpen || !visible,
                        // 上下文菜单打开/收起期间缩放直接跳到位, 不演缩小弹簧;
                        // 被面板之类盖住不算"关菜单", 不能借这一下跳到选中尺寸。
                        snapScale = menuForId == source.id || (!visible && !aboveOpen),
                        // 面板/密码框/儿童长辈界面盖着: 一律按"没选中"画, 不看焦点状态。
                        forcedIdle = aboveOpen,
                        // 淡出走卡片自己的 opacity(和一级菜单 saverFade 同一处), 不用外层 alpha:
                        // 外层 alpha 会让卡片走离屏合成, 32dp 圆角在这段时间里会丢掉, 只剩方角
                        opacity = { (if (shifted in -1..1) 1f else 0f) * (1f - cardFade) },
                        onClick = { if (movingId == null) {
                            if (source.url.isBlank()) {
                                bannerMsg = "「${source.name}」暂未设置直播地址"
                            } else if (source.liveStatus == 2) {
                                val oldName = sources.find { it.id == currentId }?.name ?: "央视网快看"
                                bannerMsg = "「${source.name}」未开播，请继续观看「$oldName」"
                            } else {
                                onSelect(source.id); onDismiss()
                            }
                        } },
                        onLongPress = { if (movingId == null && !onHomeLocked()) menuForId = source.id },
                        rowEnd = index % columns == columns - 1 || index == sources.size - 1,
                        // 和一级菜单一样: 底板开着时名字画在底板上, 不占卡片内部高度,
                        // 否则卡片里的图会矮一截, 和一级菜单对不上
                        showName = if (AerialSettings.homePlate) showAllNames else showAllNames || focusedId == source.id,
                        nameOnPlate = AerialSettings.homePlate,
                    )
                }
                }
            }
            // 磨砂提示统一走 GlassToast: 出现时从屏底滑上来, 消失时滑下去
            GlassToast(
                message = if (movingId != null) "用方向键移动 · 按确定键完成" else null,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
            GlassToast(
                message = bannerMsg,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
            if (menuForId != null) {
                val source = sources.find { it.id == menuForId } ?: return@BoxWithConstraints
                val sourceIndex = sources.indexOf(source)
                val menuCol = sourceIndex % columns
                val menuRowFromTop = sourceIndex / columns
                // 上下文菜单位置：在该卡片正上方弹出(菜底距卡顶20dp)
                val menuBottomPad = screenH - rowY(menuRowFromTop) + 20.dp
                val mainFirst = remember { FocusRequester() }
                val qualityFirst = remember { FocusRequester() }
                // 只在菜单真的开着时抢焦点: 选档后 menuForId 归空、浮层随即关闭, 这里若再
                // 请求一次会打到正在被移除的节点, 焦点搜索最后落到右上角控制中心按钮。
                LaunchedEffect(menuForId, menuPage) {
                    if (menuForId == null) return@LaunchedEffect
                    when (menuPage) {
                        LiveMenuPage.Quality -> qualityFirst.requestFocus()
                        LiveMenuPage.Main -> mainFirst.requestFocus()
                        else -> Unit
                    }
                }
                // 可选固定档; 多档的房才挂「自动」入口(单档房切来切去没意义)
                val fixedOptions = LiveQualityOptions.options(source.id).filter { it != LiveQualityOptions.AUTO_QN }
                // 复测用: 记下这张卡的 URL 与 B 站判定, 菜单缺「直播画质」时能直接看出是判定错了
                // 还是这源本来就不是 B 站、没有档位可选。
                DiagLog.i(
                    "直播菜单调试: 上下文 source=${source.id} url=${source.url} " +
                        "isBili=${source.isBilibili} biliStream=${source.isBilibiliStream} " +
                        "status=${source.liveStatus} options=$fixedOptions",
                )
                // 非当前源在菜单里改完画质后菜单不关: 偏好已写入 prefs, 但 prefs 不是 Compose 状态,
                // 这里记一下本次选的档, 才能把勾移过去
                var pickedQn by remember(source.id) { mutableStateOf<Int?>(null) }
                val currentQn = pickedQn ?: AerialSettings.effectiveLiveQn(source.id)
                val displayOptions = if (fixedOptions.size >= 2) fixedOptions + LiveQualityOptions.AUTO_QN else fixedOptions
                // 实际会落到的档: 目标 qn 不在可选列表里(例如全局档 800)就取不超过它的最高档
                val selectedQn = when {
                    currentQn == LiveQualityOptions.AUTO_QN -> LiveQualityOptions.AUTO_QN
                    currentQn == 0 -> fixedOptions.firstOrNull() ?: 0
                    fixedOptions.contains(currentQn) -> currentQn
                    else -> fixedOptions.filter { it <= currentQn }.maxOrNull() ?: fixedOptions.firstOrNull() ?: 0
                }
                // 自动档括号: 本次运行实际解析到哪一档就回填哪一档, 没解析出来先只显示「自动」
                fun qualityLabel(qn: Int): String = when {
                    qn == LiveQualityOptions.AUTO_QN -> LiveQualityOptions.activeQn(source.id)?.let {
                        "${LiveQualityOptions.label(LiveQualityOptions.AUTO_QN)}(${LiveQualityOptions.label(it)})"
                    } ?: LiveQualityOptions.label(LiveQualityOptions.AUTO_QN)
                    else -> LiveQualityOptions.label(qn)
                }
                Column(
                    Modifier
                        .align(Alignment.BottomStart)
                        .padding(
                            start = gridMargin + (tileW + gridGap) * menuCol + tileW / 2 - 125.dp,
                            bottom = menuBottomPad,
                        )
                        .width(250.dp)
                        .liquidGlass(20.dp)
                        .padding(8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    BasicText(
                        when (menuPage) {
                            LiveMenuPage.Quality -> "直播画质"
                            else -> source.name
                        },
                        style = TextStyle(Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold),
                        modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 6.dp),
                    )
                    if (menuPage == LiveMenuPage.Main) {
                        MenuRow(Glyph.Move, "移动", { movingId = source.id; menuForId = null }, focusRequester = mainFirst)
                        if (source.id != "preset_2") {
                            MenuRow(Glyph.EyeSlash, "从直播菜单隐藏", {
                                // 记录被隐藏项在旧列表中的索引, 用于隐藏后转移焦点到相邻项
                                hiddenIndex = sources.indexOf(source)
                                onHide(source.id); menuForId = null
                            })
                        }
                        if (source.isBilibiliStream) {
                            // 未开播的房(B 站客户端同样不给画质选项): 入口保留, 点进去只提示不换档,
                            // 因为没开播时 API 拿不到 accept_qn, 档位只能靠兜底三档, 选出来的档也没意义
                            MenuRow(
                                Glyph.Hdmi,
                                "直播画质",
                                {
                                    if (source.liveStatus == 2) {
                                        onGlobalToast("「${source.name}」未开播，不支持调整画质")
                                    } else {
                                        menuPage = LiveMenuPage.Quality
                                    }
                                },
                                trailing = "›",
                            )
                        }
                        if (source.id != "preset_2") {
                            MenuRow(Glyph.Trash, "删除", { onDelete(source.id); menuForId = null }, destructive = true)
                        }
                    } else {
                        displayOptions.forEachIndexed { index, qn ->
                            MenuRow(
                                if (qn == selectedQn) Glyph.Check else Glyph.Antenna,
                                qualityLabel(qn),
                                {
                                    onPickQuality(source.id, qn)
                                    if (source.id == currentId) {
                                        // 改的是正在看的这一路: 先把焦点还给卡片再关浮层,
                                        // 否则焦点会落到右上角控制中心按钮
                                        dismissAfterFocus = true
                                        menuForId = null
                                    } else {
                                        // 未观看的源: 只记偏好, 菜单留着可以接着调
                                        pickedQn = qn
                                    }
                                },
                                focusRequester = if (index == 0) qualityFirst else null,
                            )
                        }
                    }
                }
            }

            // 弹幕设置浮层: 从网格屏顶部常驻「弹幕设置」展开, 档位/屏蔽复用既有行组件
            // 只在直播菜单可见时组合: 退回一级菜单不留透明浮层/弹窗, 也不把焦点漏给隐藏胶囊。
            if ((visible || homeDmBarVisible) && dmPanelOpen) {
                LaunchedEffect(Unit) { dmPanelFirst.requestFocus() }
                Column(
                    Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = 42.dp, bottom = 60.dp)
                        .width(260.dp)
                        .onGloballyPositioned { dmPanelLeft.value = it.positionInRoot().x }
                        .bubbleGlass(
                            corner = 20.dp,
                            tailHalf = 9.dp,
                            tailHeight = 12.dp,
                            tailOnTop = true,
                            tailX = { with(density) { (dmSettingsCenter.value - dmPanelLeft.value).toDp() } },
                        )
                        .padding(8.dp)
                        .verticalScroll(rememberScrollState()),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 6.dp),
                    ) {
                        GlyphIcon(Glyph.Sliders, Color.White, 18.dp)
                        Spacer(Modifier.width(10.dp))
                        BasicText(
                            "弹幕设置",
                            style = TextStyle(Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold),
                        )
                    }
                    val areaOptions = listOf(10, 25, 50, 75, 100)
                    val areaIdx = areaOptions.indexOf(AerialSettings.danmakuArea).coerceAtLeast(0)
                    val speedNames = listOf("极慢", "较慢", "适中", "较快", "极快")
                    DmSectionTitle("显示区域")
                    SliderRow(
                        glyph = Glyph.Move,
                        label = "显示区域",
                        level = areaIdx / 4f,
                        value = "${AerialSettings.danmakuArea}%",
                        steps = 4,
                        onStep = { by ->
                            val n = (areaIdx + by).coerceIn(0, 4)
                            AerialSettings.chooseDanmakuArea(areaOptions[n])
                        },
                        focusRequester = dmPanelFirst,
                        onClick = {},
                    )
                    DmSectionTitle("不透明度")
                    SliderRow(
                        glyph = Glyph.EyeSlash,
                        label = "不透明度",
                        level = (AerialSettings.danmakuOpacity - 20) / 80f,
                        value = "${AerialSettings.danmakuOpacity}%",
                        steps = 16,
                        onStep = { by -> AerialSettings.chooseDanmakuOpacity(AerialSettings.danmakuOpacity + by * 5) },
                        onClick = {},
                    )
                    DmSectionTitle("字体大小")
                    SliderRow(
                        glyph = Glyph.Av,
                        label = "字体大小",
                        level = (AerialSettings.danmakuFont - 50) / 150f,
                        value = "${AerialSettings.danmakuFont}%",
                        steps = 15,
                        onStep = { by -> AerialSettings.chooseDanmakuFont(AerialSettings.danmakuFont + by * 10) },
                        onClick = {},
                    )
                    DmSectionTitle("弹幕速度")
                    SliderRow(
                        glyph = Glyph.Speaker,
                        label = "弹幕速度",
                        level = (AerialSettings.danmakuSpeed - 1) / 4f,
                        value = speedNames[(AerialSettings.danmakuSpeed - 1).coerceIn(0, 4)],
                        steps = 4,
                        onStep = { by -> AerialSettings.chooseDanmakuSpeed(AerialSettings.danmakuSpeed + by) },
                        onClick = {},
                    )
                    DmSectionTitle("屏蔽")
                    DanmakuBlockGrid()
                }
            }
            DanmakuSendDialog(visible = (visible || homeDmBarVisible) && showSend, roomId = dmRoomId, onDismiss = { showSend = false })
        }
    }
}

/** 屏蔽四态选项: (顶部, 底部) 两路是否屏蔽。 */
private data class BlockOption(val label: String, val top: Boolean, val bottom: Boolean)

private val dmBlockOptions = listOf(
    BlockOption("不屏蔽", false, false),
    BlockOption("顶部和底部", true, true),
    BlockOption("顶部", true, false),
    BlockOption("底部", false, true),
)

/** 屏蔽单选网格: 两列两行, 选中态加深底色。 */
@Composable
private fun DanmakuBlockGrid() {
    val cur = AerialSettings.danmakuBlockTop to AerialSettings.danmakuBlockBottom
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        dmBlockOptions.chunked(2).forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { opt ->
                    val selected = opt.top to opt.bottom == cur
                    BlockChip(
                        label = opt.label,
                        selected = selected,
                        modifier = Modifier.width(104.dp),
                        onClick = { AerialSettings.chooseDanmakuBlock(opt.top, opt.bottom) },
                    )
                }
            }
        }
    }
}

/** 屏蔽单选胶囊: 选中 FillStrong 底 + 勾, 未选中 Fill 底。 */
@Composable
private fun BlockChip(label: String, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Pressable(onClick = onClick, modifier = modifier, label = label) { state ->
        val bg by animateColorAsState(
            when {
                state.focused -> Palette.Focus
                selected -> Palette.FillStrong
                else -> Palette.Fill
            },
            tween(140, easing = Motion.EaseOut), label = "block-chip-bg",
        )
        val fg = if (state.focused) Palette.OnFocus else Color.White.copy(alpha = 0.9f)
        Row(
            Modifier
                .clip(RoundedCornerShape(14.dp))
                .drawBehind { drawRect(bg) }
                .height(38.dp)
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (selected) GlyphIcon(Glyph.Check, fg, 16.dp)
            BasicText(label, style = Type.Callout.copy(color = fg))
        }
    }
}

/** 设置面板分组小标题: 次要色, 占满行居左, 与档位行对齐。 */
@Composable
private fun DmSectionTitle(text: String) {
    BasicText(
        text,
        style = Type.Callout.copy(color = Palette.SecondaryLabel, textAlign = TextAlign.Start),
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 14.dp, top = 10.dp, bottom = 2.dp),
    )
}

/** 顶部弹幕常驻胶囊: 与控制中心 StatusPill 同高同圆角, 横向焦点可导航。 */
@Composable
private fun DmPill(
    glyph: Glyph,
    label: String,
    trailing: String? = null,
    focusRequester: FocusRequester,
    left: FocusRequester? = null,
    right: FocusRequester? = null,
    down: FocusRequester? = null,
    enabled: Boolean = true,
    lit: Boolean = false,
    onClick: () -> Unit,
) {
    Pressable(
        onClick = onClick,
        enabled = enabled,
        focusRequester = focusRequester,
        focusedScale = 1.08f,
        label = label,
        modifier = Modifier.focusProperties {
            up = FocusRequester.Cancel
            this.left = left ?: FocusRequester.Cancel
            this.right = right ?: FocusRequester.Cancel
            this.down = down ?: FocusRequester.Cancel
        },
    ) { state ->
        val active = state.focused || lit
        val bg by animateColorAsState(
            if (active) Palette.Focus else Palette.FillStrong,
            tween(160, easing = Motion.EaseOut), label = "dm-pill-bg",
        )
        val fg = if (active) Palette.OnFocus else Color.White.copy(alpha = 0.9f)
        Row(
            Modifier
                .clip(RoundedCornerShape(50))
                .drawBehind { drawRect(bg) }
                .height(34.dp)
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            GlyphIcon(glyph, fg, 17.dp)
            BasicText(label, style = Type.Callout.copy(color = fg))
            if (trailing != null) {
                BasicText(trailing, style = Type.Callout.copy(color = fg.copy(alpha = 0.6f)))
            }
        }
    }
}
