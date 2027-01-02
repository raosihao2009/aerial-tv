package app.orchard.tv.ui.home

import androidx.activity.compose.BackHandler
import android.view.KeyEvent as NativeKeyEvent
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.animateFloat
import androidx.compose.foundation.Canvas
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.focusable
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.type
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.res.stringResource
import app.orchard.tv.R
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt
import app.orchard.tv.apps.danmaku.DanmakuApi
import app.orchard.tv.apps.BiliAccount
import app.orchard.tv.settings.AerialSettings
import app.orchard.tv.system.DiagLog
import app.orchard.tv.ui.components.Pressable
import app.orchard.tv.ui.components.bubbleGlass
import app.orchard.tv.ui.components.consumeTaps
import app.orchard.tv.ui.components.smoothBackground
import app.orchard.tv.ui.control.SliderRow
import app.orchard.tv.ui.theme.Glyph
import app.orchard.tv.ui.theme.GlyphIcon
import app.orchard.tv.ui.theme.Motion
import app.orchard.tv.ui.theme.Palette
import app.orchard.tv.ui.theme.Type
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 弹幕三按钮 + 设置浮层 + 发送弹窗, 一级菜单与二级直播菜单共用同一套。
 *
 * 两档槽宽, 统一锚定「弹幕设置」按钮的两种态:
 *  - 宽槽 DmPillSelectedWidth: 选中(持焦/高亮)的按钮, 以及常驻文字的弹幕开关; 图标+文字居中。
 *  - 窄槽 DmPillIconWidth: 其余未选中按钮, 只留图标居中。
 * 控制中心胶囊不在此规则内, 保持自身宽度。
 */
private val DmPillSelectedWidth = 112.dp
private val DmPillIconWidth = 46.dp

/**
 * @param visible 按钮条是否显示(一级预览卡 / 二级菜单打开)。
 * @param danmakuLive 当前源是否 B 站流, 非 B 站不挂入口。
 * @param sourceUrl 当前源地址, 用于解析房间号。
 * @param controlCenterOpen 控制中心盖上来时按钮条一并隐藏。
 * @param downTo 按钮方向键 down 回当前卡片的 requester。
 * @param rightNeighbor 最右「自动沉浸」按钮的右邻(一级菜单的控制中心胶囊)。
 */
@Composable
internal fun DmControlBar(
    visible: Boolean,
    danmakuLive: Boolean,
    sourceUrl: String?,
    /** 当前源直播状态: 1 开播 / 2 下播 / 0 未知; 下播房不能发弹幕。 */
    sourceLiveStatus: Int = 0,
    controlCenterOpen: Boolean,
    dmToggle: FocusRequester,
    dmSettings: FocusRequester,
    dmSend: FocusRequester,
    dmAutoImmersive: FocusRequester,
    downTo: FocusRequester? = null,
    rightNeighbor: FocusRequester? = null,
    /** 按钮条入场透明度(跟随所在菜单淡入), 弹幕三按钮与控制中心胶囊共用。 */
    barAlpha: Float = 1f,
    /** 控制中心胶囊(trailingSlot)可见性: 与弹幕三按钮解耦, 焦点在非直播卡时弹幕隐藏、胶囊仍在。 */
    pillVisible: Boolean = true,
    /**
     * 弹幕三按钮瞬时隐藏门控。默认 !visible(一级: 离开直播卡即隐); 二级菜单传 aboveOpen,
     * 菜单关闭时 visible 变 false 不再压弹幕, 弹幕与胶囊一起跟随 barAlpha 淡出, 避免弹幕先隐、
     * 胶囊后隐的节奏不齐。
     */
    dmInstantHidden: Boolean? = null,
    /** 从控制中心退回胶囊那一帧: 弹幕三按钮一并不可聚焦, 焦点只归胶囊, 不参与争抢。 */
    returningToPill: Boolean = false,
    /**
     * 直播二级菜单关闭后的归还窗口: 唯一目标是直播载体卡, 弹幕三按钮一并不可聚焦,
     * 否则卡片还没放开、焦点重搜先落组合顺序靠前的弹幕按钮, 卡片兜底拽不回来(焦点悬空)。
     */
    restoreWindow: Boolean = false,
    /**
     * 菜单正在关闭退场(淡出段): 顶部按钮强制常态、不可聚焦, 不保留焦点高亮/缩放,
     * 避免退场过程中白底高亮或缩放框闪一下被用户看到。
     */
    retiring: Boolean = false,
    /** 个性化面板/家长密码/儿童长辈模式盖上来: 控制中心胶囊一并瞬时隐藏(弹幕行已由 visible 门控)。 */
    aboveOpen: Boolean = false,
    trailingSlot: @Composable () -> Unit = {},
    onDmPanelChange: (Boolean) -> Unit = {},
    onShowSendChange: (Boolean) -> Unit = {},
    // 弹幕三按钮当前是否持焦: 一级退场时用来区分"从顶部条退场"还是"本来就在卡片上",
    // 只有前者才在退场段把背景卡片禁用、挡焦点重搜提前点亮。
    onDmFocused: (Boolean) -> Unit = {},
    /** 全局 toast 提示(未登录发弹幕等): 由上层接走展示。 */
    onToast: (String) -> Unit = {},
    /** 直播正在加载: 最右追加一颗不可聚焦的加载胶囊; UI 隐藏(沉浸)时保留在右上原位。 */
    loading: Boolean = false,
    /** 动态壁纸态(航拍/自己的视频)才显示的壁纸声音胶囊焦点; 非壁纸态不进焦点树。 */
    wallpaperSoundReq: FocusRequester? = null,
    /** 是否动态壁纸态: 决定壁纸声音胶囊显隐。 */
    wallpaperSoundVisible: Boolean = false,
    /**
     * 卡片上下文菜单 / 文件夹打开期间: 顶部按钮保留可见但一律不可聚焦, 焦点留在菜单内;
     * 视觉上与仍在背后的控制中心胶囊保持一致, 不被菜单抢焦也不隐藏。
     */
    menuOpen: Boolean = false,
    // —— 自定义/关注/电视频道 分组筛选钮(最左) ——
    /** 当前选中组: custom/follow/tv, 决定钮图标/标签。 */
    liveGroup: String = "custom",
    showSwitch: Boolean = false,
    switchReq: FocusRequester? = null,
    onJumpGroup: () -> Unit = {},
    /** 点选分组列表后回调(custom/follow/tv); 未登录/受限等拦截由上层处理。 */
    onPickGroup: (String) -> Unit = {},
    /** 分组选择三角窗是否开着: 由上层持有, 开着期间不定时自动沉浸、背后卡片/胶囊不抢焦。 */
    switchMenuOpen: Boolean = false,
    onSwitchMenuChange: (Boolean) -> Unit = {},
) {
    var dmRoomId by remember(sourceUrl) { mutableStateOf<Long?>(null) }
    // onClick 是普通 lambda, 不能在回调里取 @Composable 字符串资源, 顶层先取好。
    val danmakuLockedMsg = stringResource(R.string.st_danmaku_login_locked)
    val danmakuOfflineMsg = stringResource(R.string.st_danmaku_offline)
    val danmakuNoRoomMsg = stringResource(R.string.st_danmaku_no_room)
    val tabCustomMsg = stringResource(R.string.st_live_tab_custom)
    val tabFollowMsg = stringResource(R.string.st_live_tab_follow)
    val tabTvMsg = stringResource(R.string.st_live_tab_tv)
    var dmPanelOpen by remember { mutableStateOf(false) }
    var showSend by remember { mutableStateOf(false) }
    // 分组选择三角窗: 锚定切换钮, 三行列表点选; 打开期间焦点留在浮层内。状态由上层持有。
    var switchCenterX by remember { mutableStateOf(0f) }
    var switchBottom by remember { mutableStateOf(0f) }
    val switchMenuFirst = remember { FocusRequester() }
    val switchMenuSecond = remember { FocusRequester() }
    val switchMenuThird = remember { FocusRequester() }
    // 弹幕组当前是否有按钮持焦(任一获得即为 true, 全失焦为 false)。
    var dmFocused by remember { mutableStateOf(false) }
    LaunchedEffect(dmFocused) { onDmFocused(dmFocused) }
    // 弹幕瞬时隐藏: 一级按 visible, 二级按 aboveOpen(菜单关闭走 barAlpha 淡出, 不瞬时压)。
    val instantHide = dmInstantHidden ?: !visible
    // 弹幕行独立渐显渐隐: instantHide/控制中心盖上来时淡出, 与胶囊同 220ms EaseInOut 节奏,
    // 不再被布尔瞬时压成透明(一级关闭菜单/离开直播卡弹幕不再一闪即隐)。
    val dmAlpha by animateFloatAsState(
        targetValue = if (controlCenterOpen || instantHide) 0f else 1f,
        animationSpec = tween(220, easing = Motion.EaseInOut),
        label = "dmAlpha",
    )
    val dmPanelFirst = remember { FocusRequester() }
    val reqOpacity = remember { FocusRequester() }
    val reqFont = remember { FocusRequester() }
    val reqSpeed = remember { FocusRequester() }
    val reqBlock = List(4) { remember { FocusRequester() } }
    val dmLoading = remember { FocusRequester() }
    // 加载胶囊当前是否持焦; 加载结束时据此把焦点归还控制中心胶囊, 避免节点摘除后焦点悬空重搜。
    var dmLoadingFocused by remember { mutableStateOf(false) }
    // 设置胶囊在根 Box 的中心 x / 底 y(px), 浮层据此把窗口中点对齐胶囊。
    var settingsCenterX by remember { mutableStateOf(0f) }
    var settingsBottom by remember { mutableStateOf(0f) }

    LaunchedEffect(sourceUrl) {
        dmRoomId = withContext(Dispatchers.IO) { DanmakuApi.resolveRoomId(sourceUrl) }
    }
    LaunchedEffect(dmPanelOpen) {
        onDmPanelChange(dmPanelOpen)
        if (!dmPanelOpen && visible) runCatching { dmSettings.requestFocus() }
    }
    LaunchedEffect(showSend) {
        onShowSendChange(showSend)
        // 发弹幕墙关闭后焦点归还发弹幕按钮, 与设置浮层关闭回设置按钮同一套;
        // 否则弹窗退场后焦点悬空, Compose 重搜会落到卡片或弹幕开关胶囊上。
        if (!showSend && visible) runCatching { dmSend.requestFocus() }
    }
    var prevLoading by remember { mutableStateOf(loading) }
    // 加载胶囊在加载期间是否持过焦: 摘除瞬间失焦回调会先把 dmLoadingFocused 清零,
    // 单靠实时标志门控会跳过归还; latch 跨那一帧保留持焦事实, 结束后再复位。
    var loadingHadFocus by remember { mutableStateOf(false) }
    LaunchedEffect(loading) {
        if (prevLoading && !loading && loadingHadFocus) {
            // 同帧 requestFocus 会被摘除竞争吞掉; 等本帧退场布局完成, 再把焦点交还控制中心胶囊。
            withFrameNanos { }
            runCatching { rightNeighbor?.requestFocus() }
        }
        loadingHadFocus = false
        prevLoading = loading
    }

    Box(Modifier.fillMaxSize()) {
        // 顶部胶囊行: 弹幕三按钮与控制中心胶囊(trailingSlot)分别按各自可见性压 alpha;
        // 不再整体压条, 否则焦点在非直播卡时弹幕隐藏会把胶囊一并藏掉。
        Row(
            Modifier
                .align(Alignment.TopEnd)
                .padding(top = 28.dp, end = 42.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (danmakuLive) {
                Row(
                    Modifier
                        // 两档槽宽: 选中/开关常驻走宽槽, 其余未选中走窄图标槽; 组宽随槽位贴合, 聚焦不扩槽、整组不挪。
                        .graphicsLayer {
                            alpha = dmAlpha * barAlpha
                            compositingStrategy = CompositingStrategy.ModulateAlpha
                        },
                    horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.Start),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DmPill(
                        glyph = Glyph.DanmuToggle,
                        label = "弹幕显示",
                        trailing = if (AerialSettings.danmakuOn) "开" else "关",
                        switchOn = AerialSettings.danmakuOn,
                        focusRequester = dmToggle,
                        left = FocusRequester.Cancel,
                        right = dmSend,
                        down = downTo,
                        enabled = visible && !menuOpen && !dmPanelOpen && !showSend && !returningToPill && !controlCenterOpen && !restoreWindow,
                        retiring = retiring,
                        // 与其余三键一致: 未持焦只留图标, 持焦/高亮才补名字与开关状态, 不再常驻文字填充。
                        onFocusState = { focused -> dmFocused = focused },
                        onClick = { AerialSettings.chooseDanmakuOn(!AerialSettings.danmakuOn) },
                    )
                    DmPill(
                        glyph = Glyph.DanmuSend,
                        label = "发送弹幕",
                        focusRequester = dmSend,
                        left = dmToggle,
                        right = dmSettings,
                        down = downTo,
                        enabled = visible && !menuOpen && !dmPanelOpen && !showSend && !returningToPill && !controlCenterOpen && !restoreWindow,
                        // 弹幕墙打开期间焦点在输入框, 按钮自身不持有焦点, 用 lit 保持白底高亮。
                        lit = showSend,
                        retainOnLose = showSend,
                        retiring = retiring,
                        onFocusState = { focused -> dmFocused = focused },
                        onClick = {
                            // 未登录 / 下播房 / 未解析到房间号: 弹提示、不打开输入弹窗; 弹幕开关是看弹幕用的, 匿名可用不拦。
                            when {
                                !BiliAccount.loggedIn -> onToast(danmakuLockedMsg)
                                sourceLiveStatus == 2 -> onToast(danmakuOfflineMsg)
                                dmRoomId == null -> onToast(danmakuNoRoomMsg)
                                else -> showSend = true
                            }
                        },
                    )
                    // 设置胶囊: 记录其在根 Box 的位置, 浮层窗口中点对齐胶囊中心。
                    Box(
                        Modifier.onGloballyPositioned {
                            val r = it.boundsInRoot()
                            settingsCenterX = r.center.x
                            settingsBottom = r.bottom
                        },
                    ) {
                        DmPill(
                            glyph = Glyph.Sliders,
                            label = "弹幕设置",
                            focusRequester = dmSettings,
                            left = dmSend,
                            right = dmAutoImmersive,
                            down = downTo,
                            enabled = visible && !menuOpen && !dmPanelOpen && !showSend && !returningToPill && !controlCenterOpen && !restoreWindow,
                            lit = dmPanelOpen,
                            retainOnLose = dmPanelOpen,
                            retiring = retiring,
                            onFocusState = { focused -> dmFocused = focused },
                            onClick = { dmPanelOpen = true },
                        )
                    }
                    DmPill(
                        glyph = Glyph.AutoImmersive,
                        label = "自动沉浸",
                        trailing = if (AerialSettings.autoImmersiveOn) "开" else "关",
                        switchOn = AerialSettings.autoImmersiveOn,
                        focusRequester = dmAutoImmersive,
                        left = dmSettings,
                        // 无跳转钮时: 动态壁纸态先指壁纸声音胶囊, 否则回落控制中心 rightNeighbor(不再落 Cancel 断链); 有跳转钮仍指跳转钮。
                        // 注意必须按 wallpaperSoundVisible 门控: 壁纸声音胶囊未挂载时 wallpaperSoundReq 仍是常驻非空, 直接指会跳到悬空 requester。
                        right = switchReq ?: if (wallpaperSoundVisible) wallpaperSoundReq else rightNeighbor,
                        down = downTo,
                        enabled = visible && !menuOpen && !dmPanelOpen && !showSend && !returningToPill && !controlCenterOpen && !restoreWindow,
                        retiring = retiring,
                        onFocusState = { focused -> dmFocused = focused },
                        onClick = { AerialSettings.chooseAutoImmersiveOn(!AerialSettings.autoImmersiveOn) },
                    )
                }
            }
            // 自定义/关注 分组跳转钮: 排在自动沉浸与控制中心之间; 与弹幕组同一淡出节奏(dmAlpha*barAlpha),
            // 退场段冻结常态, 不能挂在淡出层外, 否则菜单关闭/退场后胶囊会残留可见。
            if (showSwitch) {
                Box(
                    Modifier
                        .onGloballyPositioned {
                            val r = it.boundsInRoot()
                            switchCenterX = r.center.x
                            switchBottom = r.bottom
                        }
                        .graphicsLayer {
                            alpha = dmAlpha * barAlpha
                            compositingStrategy = CompositingStrategy.ModulateAlpha
                        },
                ) {
                    DmPill(
                        glyph = when (liveGroup) { "follow" -> Glyph.Folder; "tv" -> Glyph.Hdmi; else -> Glyph.Grid },
                        label = when (liveGroup) { "follow" -> tabFollowMsg; "tv" -> tabTvMsg; else -> tabCustomMsg },
                        focusRequester = switchReq ?: FocusRequester.Cancel,
                        left = dmAutoImmersive,
                        right = if (wallpaperSoundVisible) wallpaperSoundReq else rightNeighbor,
                        down = downTo,
                        enabled = visible && !menuOpen && !dmPanelOpen && !switchMenuOpen && !showSend && !returningToPill && !controlCenterOpen && !restoreWindow,
                        lit = switchMenuOpen,
                        retainOnLose = switchMenuOpen,
                        retiring = retiring,
                        onClick = { onSwitchMenuChange(true) },
                    )
                }
            }
            // 壁纸声音胶囊: 仅动态壁纸态显示; 开/静音由图标(Speaker/SpeakerMuted)区分, 不再画红绿圆点。
            // 可聚焦门控独立于弹幕组 visible(壁纸态弹幕组恒隐, 复用它会导致本胶囊不可聚焦)。
            if (wallpaperSoundVisible) {
                DmPill(
                    glyph = if (AerialSettings.wallpaperSoundOn) Glyph.Speaker else Glyph.SpeakerMuted,
                    label = "壁纸声音",
                    trailing = if (AerialSettings.wallpaperSoundOn) "开" else "关",
                    focusRequester = wallpaperSoundReq ?: FocusRequester.Cancel,
                    left = switchReq ?: dmAutoImmersive,
                    right = rightNeighbor,
                    down = downTo,
                    enabled = wallpaperSoundVisible && !menuOpen && !controlCenterOpen && !restoreWindow && !returningToPill && !showSend,
                    retiring = retiring,
                    onClick = { AerialSettings.chooseWallpaperSound(!AerialSettings.wallpaperSoundOn) },
                )
            }
            // 控制中心胶囊: 可见性与弹幕三按钮解耦; 只在控制中心盖上来时瞬时隐藏,
            // 其余显隐吃 barAlpha(一级=pillAlpha)动画淡出, 不被 pillVisible 布尔旁路。
            // ModulateAlpha 不靠离屏 buffer, 避免外层 alpha 合成把内层圆角背景裁成方角。
            Box(
                Modifier.graphicsLayer {
                    // 个性化/密码/儿童盖上来瞬时隐藏; 控制中心面板打开期间入口胶囊保持可见并 lit 白底。
                    alpha = if (aboveOpen) 0f else barAlpha
                    compositingStrategy = CompositingStrategy.ModulateAlpha
                },
            ) {
                trailingSlot()
            }
            // 直播加载胶囊: 追加在控制中心胶囊最右; 面板/控制中心盖上来瞬时隐藏。
            // 加载中(loading=true)时不随 barAlpha 退去: 沉浸隐藏/退场段也保留这颗加载提示,
            // 否则沉浸后切源换房重新加载看不到反馈; 焦点门控仍走 enabled, 保留视觉但不抢焦。
            if (loading) {
                Box(
                    Modifier.graphicsLayer {
                        alpha = if (aboveOpen || controlCenterOpen) 0f else (if (loading) 1f else barAlpha)
                        compositingStrategy = CompositingStrategy.ModulateAlpha
                    },
                ) {
                    LoadingPill(
                        focusRequester = dmLoading,
                        left = rightNeighbor,
                        down = downTo,
                        // 与弹幕胶囊同一套可聚焦门控: 二级菜单关闭/浮层接管/退场窗口等隐藏态不进焦点树,
                        // 否则残留的隐藏加载胶囊会被兜底重搜索中, 持焦却被透明压掉看不到白底, 归还又落空。
                        enabled = visible && !menuOpen && !dmPanelOpen && !showSend && !returningToPill && !controlCenterOpen && !restoreWindow,
                        onFocusState = { focused ->
                            DiagLog.i("加载胶囊焦点: focused=$focused loading=$loading visible=$visible")
                            dmLoadingFocused = focused
                            if (focused) loadingHadFocus = true
                        },
                    )
                }
            }
        }

        // 设置浮层: 窗口中点对齐设置胶囊中心, 三角落在胶囊正下方。
        if (visible && dmPanelOpen) {
            Column(
                Modifier
                    .align(Alignment.TopStart)
                    .offset {
                        IntOffset(
                            (settingsCenterX - 130.dp.toPx()).roundToInt(),
                            (settingsBottom + 12.dp.toPx()).roundToInt(),
                        )
                    }
                    .width(260.dp)
                    .bubbleGlass(
                        corner = 20.dp,
                        tailHalf = 9.dp,
                        tailHeight = 12.dp,
                        tailOnTop = true,
                        tailAtCenter = true,
                        tailX = { 0.dp },
                    )
                    .consumeTaps()
                    // 浮层内 BACK 第一下就关窗, 不依赖 BackHandler 回调栈, 避免被外层抢先吃掉。
                    .onKeyEvent { e ->
                        if (e.nativeKeyEvent.keyCode == NativeKeyEvent.KEYCODE_BACK && e.type == KeyEventType.KeyDown) {
                            dmPanelOpen = false
                            true
                        } else false
                    }
                    .padding(14.dp)
                    .verticalScroll(rememberScrollState())
                    // 根不可聚焦: 打开焦点直接落首个滑块; 仅保留导航边界 Cancel, 防止出浮层。
                    .focusProperties {
                        canFocus = false
                        up = FocusRequester.Cancel
                        down = FocusRequester.Cancel
                        left = FocusRequester.Cancel
                        right = FocusRequester.Cancel
                    }
                    .focusable(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                val areaOptions = listOf(10, 25, 50, 75, 100)
                val areaIdx = areaOptions.indexOf(AerialSettings.danmakuArea).coerceAtLeast(0)
                val speedNames = listOf("极慢", "较慢", "适中", "较快", "极快")
                DmSectionTitle("显示区域")
                SliderRow(
                    glyph = Glyph.Area,
                    label = "显示区域",
                    level = areaIdx / 4f,
                    value = "${AerialSettings.danmakuArea}%",
                    steps = 4,
                    onStep = { by ->
                        val n = (areaIdx + by).coerceIn(0, 4)
                        AerialSettings.chooseDanmakuArea(areaOptions[n])
                    },
                    focusRequester = dmPanelFirst,
                    modifier = Modifier.focusProperties {
                        up = FocusRequester.Cancel
                        down = reqOpacity
                        left = FocusRequester.Cancel
                        right = FocusRequester.Cancel
                    },
                    onClick = {},
                )
                DmSectionTitle("不透明度")
                SliderRow(
                    glyph = Glyph.Opacity,
                    label = "不透明度",
                    level = (AerialSettings.danmakuOpacity - 20) / 80f,
                    value = "${AerialSettings.danmakuOpacity}%",
                    steps = 80,
                    onStep = { by -> AerialSettings.chooseDanmakuOpacity(AerialSettings.danmakuOpacity + by) },
                    focusRequester = reqOpacity,
                    modifier = Modifier.focusProperties {
                        up = dmPanelFirst
                        down = reqFont
                        left = FocusRequester.Cancel
                        right = FocusRequester.Cancel
                    },
                    onClick = {},
                )
                DmSectionTitle("字体大小")
                SliderRow(
                    glyph = Glyph.FontSize,
                    label = "字体大小",
                    level = (AerialSettings.danmakuFont - 50) / 150f,
                    value = "${AerialSettings.danmakuFont}%",
                    steps = 150,
                    onStep = { by -> AerialSettings.chooseDanmakuFont(AerialSettings.danmakuFont + by) },
                    focusRequester = reqFont,
                    modifier = Modifier.focusProperties {
                        up = reqOpacity
                        down = reqSpeed
                        left = FocusRequester.Cancel
                        right = FocusRequester.Cancel
                    },
                    onClick = {},
                )
                DmSectionTitle("弹幕速度")
                SliderRow(
                    glyph = Glyph.Speed,
                    label = "弹幕速度",
                    level = (AerialSettings.danmakuSpeed - 1) / 4f,
                    value = speedNames[(AerialSettings.danmakuSpeed - 1).coerceIn(0, 4)],
                    steps = 4,
                    onStep = { by -> AerialSettings.chooseDanmakuSpeed(AerialSettings.danmakuSpeed + by) },
                    focusRequester = reqSpeed,
                    modifier = Modifier.focusProperties {
                        up = reqFont
                        down = reqBlock[0]
                        left = FocusRequester.Cancel
                        right = FocusRequester.Cancel
                    },
                    onClick = {},
                )
                DmSectionTitle("固定弹幕")
                DanmakuBlockGrid(reqBlock, reqSpeed)
            }
        }

        // 分组选择三角窗: 锚定切换钮, 三行列表(自定义/关注/电视), 当前组行首打勾。
        if (showSwitch && switchMenuOpen) {
            val switchOptions = listOf(
                Triple("custom", Glyph.Grid, tabCustomMsg),
                Triple("follow", Glyph.Folder, tabFollowMsg),
                Triple("tv", Glyph.Hdmi, tabTvMsg),
            )
            val switchReqs = listOf(switchMenuFirst, switchMenuSecond, switchMenuThird)
            Column(
                Modifier
                    .align(Alignment.TopStart)
                    .offset {
                        IntOffset(
                            (switchCenterX - 125.dp.toPx()).roundToInt(),
                            (switchBottom + 12.dp.toPx()).roundToInt(),
                        )
                    }
                    .width(250.dp)
                    .bubbleGlass(
                        corner = 20.dp,
                        tailHalf = 9.dp,
                        tailHeight = 12.dp,
                        tailOnTop = true,
                        tailAtCenter = true,
                        tailX = { 0.dp },
                    )
                    .consumeTaps()
                    .onKeyEvent { e ->
                        if (e.nativeKeyEvent.keyCode == NativeKeyEvent.KEYCODE_BACK && e.type == KeyEventType.KeyDown) {
                            onSwitchMenuChange(false)
                            true
                        } else false
                    }
                    // 间距对齐弹幕设置面板: 主体内边距 14dp + 末行持焦放大呼吸 6dp, 底边距弹窗 20dp。
                    // 顶部三角尖朝上占 tailHeight 一段(画在 top padding 带上), 首行在矩形体内再留 20dp, 与底部对称。
                    .padding(start = 8.dp, end = 8.dp, top = 32.dp, bottom = 20.dp)
                    .focusProperties {
                        canFocus = false
                        up = FocusRequester.Cancel
                        down = FocusRequester.Cancel
                        left = FocusRequester.Cancel
                        right = FocusRequester.Cancel
                    }
                    .focusable(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                switchOptions.forEachIndexed { index, (group, icon, label) ->
                    val selected = group == liveGroup
                    val upReq = if (index == 0) FocusRequester.Cancel else switchReqs[index - 1]
                    val downReq = if (index == switchReqs.lastIndex) FocusRequester.Cancel else switchReqs[index + 1]
                    MenuRow(
                        glyph = icon,
                        text = label,
                        onClick = {
                            onPickGroup(group)
                            onSwitchMenuChange(false)
                        },
                        selected = selected,
                        focusRequester = switchReqs[index],
                        modifier = Modifier.focusProperties {
                            up = upReq
                            down = downReq
                            left = FocusRequester.Cancel
                            right = FocusRequester.Cancel
                        },
                    )
                }
            }
        }

        // 浮层 Back 优先关闭; 打开时焦点直接落首个滑块。
        BackHandler(enabled = visible && (dmPanelOpen || switchMenuOpen)) {
            dmPanelOpen = false
            if (switchMenuOpen) onSwitchMenuChange(false)
        }
        LaunchedEffect(visible, dmPanelOpen) {
            if (dmPanelOpen) {
                runCatching { dmPanelFirst.requestFocus() }
            }
        }
        LaunchedEffect(visible, switchMenuOpen) {
            if (switchMenuOpen) {
                runCatching { switchMenuFirst.requestFocus() }
            } else if (visible) {
                runCatching { switchReq?.requestFocus() }
            }
        }

        DanmakuSendDialog(
            visible = visible && showSend,
            roomId = dmRoomId,
            onDismiss = { showSend = false },
            onToast = onToast,
        )
    }
}

/**
 * 固定弹幕可见性多选: 「顶部可见」「底部可见」两路独立开关, 可都选 / 选一个 / 都不选。
 * 底层存的仍是屏蔽位(是否屏蔽该路): 勾选=可见=对应屏蔽位取反; 不勾选=屏蔽该路。
 */
@Composable
private fun DanmakuBlockGrid(requesters: List<FocusRequester>, upReq: FocusRequester) {
    // 0=顶部, 1=底部。visible = 该路当前可见。
    val items = listOf(
        Triple("顶部可见", requesters[0], !AerialSettings.danmakuBlockTop),
        Triple("底部可见", requesters[1], !AerialSettings.danmakuBlockBottom),
    )
    Row(
        Modifier
            .fillMaxWidth()
            // 末行按钮下方补一段呼吸: 否则两枚按钮顶着面板底内边距, 持焦放大后底边像被裁掉一角(对齐 H5 .prows 底 12px)。
            .padding(bottom = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items.forEachIndexed { i, (label, req, visible) ->
            BlockChip(
                label = label,
                selected = visible,
                focusRequester = req,
                modifier = Modifier
                    .weight(1f)
                    .focusProperties {
                        up = upReq
                        down = FocusRequester.Cancel
                        left = if (i == 1) requesters[0] else FocusRequester.Cancel
                        right = if (i == 0) requesters[1] else FocusRequester.Cancel
                    },
                onClick = {
                    // 点击翻转该路: 新屏蔽位 = 当前可见(可见→取消勾选=屏蔽; 不可见→勾选=可见)。
                    if (i == 0) {
                        AerialSettings.chooseDanmakuBlock(visible, AerialSettings.danmakuBlockBottom)
                    } else {
                        AerialSettings.chooseDanmakuBlock(AerialSettings.danmakuBlockTop, visible)
                    }
                },
            )
        }
    }
}

/** 屏蔽单选胶囊: 选中 FillStrong 底 + 勾, 未选中 Fill 底; 背景铺满整格保证两列等宽。 */
@Composable
private fun BlockChip(
    label: String,
    selected: Boolean,
    focusRequester: FocusRequester? = null,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    Pressable(
        onClick = onClick,
        modifier = modifier,
        focusRequester = focusRequester,
        focusedScale = 1.03f,
        label = label,
    ) { state ->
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
                .fillMaxWidth()
                .smoothBackground({ bg }, 14.dp)
                .height(40.dp)
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        ) {
            BasicText(label, style = Type.Callout.copy(color = fg))
            if (selected) GlyphIcon(Glyph.Check, fg, 16.dp)
        }
    }
}

/** 设置面板分组小标题: 次要色, 占满行居左。 */
@Composable
private fun DmSectionTitle(text: String) {
    BasicText(
        text,
        style = Type.Callout.copy(color = Palette.SecondaryLabel, textAlign = androidx.compose.ui.text.style.TextAlign.Start),
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 14.dp, top = 10.dp, bottom = 2.dp),
    )
}

/** 顶部弹幕胶囊: 聚焦白底, 浮层开启时设置胶囊保持白底。 */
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
    retiring: Boolean = false,
    // 浮层/弹窗接管焦点期间不清持焦态: 关窗归还焦点的那一帧仍保持高亮, 避免文字/底色先闪一下。
    retainOnLose: Boolean = false,
    // 未选中也保留文字(图标+名字+后缀), 仅底色/高亮不抬; 用于常驻填充位(弹幕开关)。
    labelAlways: Boolean = false,
    // 开关类按钮当前状态: null=普通按钮; true=开(绿点), false=关(红点)。仅用于右下角状态色圆点。
    switchOn: Boolean? = null,
    onFocusState: (Boolean) -> Unit = {},
    onClick: () -> Unit,
) {
    // 退场外观冻结: 记住退场前是否持焦。退场段白底/宽度/文字/缩放随整体透明一起淡出,
    // 不可见后再摘焦恢复常态, 用户感知不到焦点变化; 节点仍不保留 canFocus, 避免退场段
    // 参与焦点重搜把卡片焦点抢走(悬空)。
    var heldFocused by remember { mutableStateOf(false) }
    val retiringState by rememberUpdatedState(retiring)
    val retainLoseState by rememberUpdatedState(retainOnLose)
    LaunchedEffect(retiring) {
        if (!retiring) heldFocused = false
    }
    Pressable(
        onClick = onClick,
        enabled = enabled,
        focusRequester = focusRequester,
        focusedScale = 1.08f,
        clipShape = RoundedCornerShape(999.dp),
        label = label,
        heldFocused = heldFocused,
        onFocusState = { focused ->
            DiagLog.i("弹幕按钮焦点: $label focused=$focused")
            // 持焦即记; 失焦时退场结束或浮层接管结束后才清, 过渡帧保留退场/接管前持焦态。
            heldFocused = if (focused) true else if (!retiringState && !retainLoseState) false else heldFocused
            onFocusState(focused)
        },
        modifier = Modifier.focusProperties {
            up = FocusRequester.Cancel
            this.left = left ?: FocusRequester.Cancel
            this.right = right ?: FocusRequester.Cancel
            this.down = down ?: FocusRequester.Cancel
        },
    ) { state ->
        val active = state.focused || lit || heldFocused
        // 宽槽: 选中态或常驻文字的弹幕开关; 窄槽: 其余未选中只留图标。
        val wide = active || labelAlways
        // 失焦方向白底瞬时褪去(tween 0), 与同帧移除的文字一起消失, 不留"白底还在、文字已没"的残留;
        // 聚焦方向保留 160ms EaseOut 渐显, 亮起仍柔和。
        val bg by animateColorAsState(
            if (active) Palette.Focus else Palette.FillStronger,
            animationSpec = if (active) tween(160, easing = Motion.EaseOut) else tween(0),
            label = "dm-pill-bg",
        )
        val fg = if (active) Palette.OnFocus else Color.White.copy(alpha = 0.9f)
        Row(
            Modifier
                .clip(RoundedCornerShape(999.dp))
                .background(bg, RoundedCornerShape(999.dp))
                .height(34.dp)
                .width(if (wide) DmPillSelectedWidth else DmPillIconWidth)
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        ) {
            // 开关类按钮: 主图标不变, 右下角一枚状态色小点(开绿/关红)。
            Box {
                GlyphIcon(glyph, fg, 16.dp)
                if (switchOn != null) {
                    Box(
                        Modifier
                            .align(Alignment.BottomEnd)
                            .size(5.dp)
                            .clip(CircleShape)
                            .background(if (switchOn) Palette.Green else Palette.Red),
                    )
                }
            }
            // 未聚焦只留图标; 聚焦才补名字(与开关状态后缀)。labelAlways 的常驻填充位保留文字。
            // 名字与后缀合进同一文本节点, 同一段落内基线绝对一致, 避免两个 Text 分别居中造成错位。
            if (active || labelAlways) {
                val annotated = buildAnnotatedString {
                    withStyle(SpanStyle(color = fg)) { append(label) }
                    if (trailing != null) {
                        // 开关状态色: 开=绿, 关=红; 非开关按钮无后缀不受影响。
                        val stateColor = if (trailing == "开") Palette.Green else Palette.Red
                        withStyle(SpanStyle(color = stateColor)) { append(" $trailing") }
                    }
                }
                // 胶囊宽度固定, 文字禁止换行: 名字与后缀挤在一行, 超宽由居中裁剪兜底。
                BasicText(annotated, style = Type.Callout, softWrap = false, maxLines = 1)
            }
        }
    }
}

/**
 * 直播加载指示胶囊: 与顶部按钮同款配色, 可聚焦 —— 持焦白底深字, 未持焦半透明深灰底白字。
 * 旋转环 + 「直播加载中」文案; 沉浸隐藏时其余按钮淡出, 它仍留在右上原位。
 */
@Composable
private fun LoadingPill(
    focusRequester: FocusRequester,
    left: FocusRequester? = null,
    down: FocusRequester? = null,
    enabled: Boolean = true,
    onFocusState: (Boolean) -> Unit = {},
) {
    val infinite = rememberInfiniteTransition(label = "load-spin")
    val angle by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing)),
        label = "load-spin-angle",
    )
    Pressable(
        onClick = {},
        enabled = enabled,
        focusRequester = focusRequester,
        focusedScale = 1.08f,
        clipShape = RoundedCornerShape(999.dp),
        label = stringResource(R.string.st_live_loading_pill),
        onFocusState = onFocusState,
        modifier = Modifier.focusProperties {
            up = FocusRequester.Cancel
            this.left = left ?: FocusRequester.Cancel
            right = FocusRequester.Cancel
            this.down = down ?: FocusRequester.Cancel
        },
    ) { state ->
        val active = state.focused
        // 未选中用蓝色半透明底 + 白字/转圈, 区别于弹幕/控制中心那几颗深灰普通胶囊; 选中仍白底深字。
        val bg by animateColorAsState(
            if (active) Palette.Focus else Palette.Blue.copy(alpha = 0.32f),
            tween(160, easing = Motion.EaseOut), label = "load-pill-bg",
        )
        val fg = if (active) Palette.OnFocus else Color.White.copy(alpha = 0.95f)
        // 背景随内容自适应宽度(不 fillMaxWidth, 避免在顶部 Row 里被撑成横贯长条);
        // 背景画在 content 根 Box 上, 尺寸=内容+内边距, 与可聚焦节点一致, 四周不露下层白。
        Box(
            Modifier
                .height(34.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(bg, RoundedCornerShape(999.dp))
                // 未选中态描边走 border(画在边界、不参与尺寸测量); 不能再用 fillMaxSize 的 Canvas 兄弟节点,
                // 其测量上报最大宽度会把本应包裹内容的 Box 撑成横贯整条的宽栏。
                .then(
                    if (!active) Modifier.border(1.5.dp, Color.White.copy(alpha = 0.95f), RoundedCornerShape(999.dp))
                    else Modifier
                )
                .padding(horizontal = 14.dp),
            contentAlignment = Alignment.Center,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            ) {
                Canvas(Modifier.size(17.dp)) {
                    val stroke = 1.5.dp.toPx()
                    val d = size.minDimension - stroke
                    drawArc(
                        color = fg,
                        startAngle = angle,
                        sweepAngle = 270f,
                        useCenter = false,
                        style = Stroke(stroke),
                        topLeft = Offset(stroke / 2, stroke / 2),
                        size = Size(d, d),
                    )
                }
                BasicText(
                    stringResource(R.string.st_live_loading_pill),
                    style = Type.Callout.copy(color = fg),
                    softWrap = false,
                    maxLines = 1,
                )
            }
        }
    }
}
