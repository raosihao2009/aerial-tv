package app.orchard.tv.ui.home

import androidx.activity.compose.BackHandler
import android.view.KeyEvent as NativeKeyEvent
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.layout.width
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.background
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt
import app.orchard.tv.apps.danmaku.DanmakuApi
import app.orchard.tv.settings.AerialSettings
import app.orchard.tv.system.DiagLog
import app.orchard.tv.ui.components.Pressable
import app.orchard.tv.ui.components.bubbleGlass
import app.orchard.tv.ui.components.consumeTaps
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
 * 选中态统一宽度: 以「弹幕设置」高亮时的胶囊宽度为基准, 三个弹幕按钮选中后等宽,
 * 图标与文字在胶囊内居中; 未聚焦只留图标, 宽度随图标收窄。
 */
private val DmPillSelectedWidth = 108.dp
private val DmGroupWidth = 360.dp

/**
 * @param visible 按钮条是否显示(一级预览卡 / 二级菜单打开)。
 * @param danmakuLive 当前源是否 B 站流, 非 B 站不挂入口。
 * @param sourceUrl 当前源地址, 用于解析房间号。
 * @param controlCenterOpen 控制中心盖上来时按钮条一并隐藏。
 * @param downTo 按钮方向键 down 回当前卡片的 requester。
 * @param rightNeighbor 最右「发弹幕」按钮的右邻(一级菜单的控制中心胶囊)。
 */
@Composable
internal fun DmControlBar(
    visible: Boolean,
    danmakuLive: Boolean,
    sourceUrl: String?,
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
) {
    var dmRoomId by remember(sourceUrl) { mutableStateOf<Long?>(null) }
    var dmPanelOpen by remember { mutableStateOf(false) }
    var showSend by remember { mutableStateOf(false) }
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
                        // 组宽固定左锚: 聚焦撑宽在组内消化, 整组左缘不动不挪; 右侧剩余由开关胶囊 fillWidth 吃掉, 不留裸空白。
                        .width(DmGroupWidth)
                        .graphicsLayer {
                            alpha = dmAlpha * barAlpha
                            compositingStrategy = CompositingStrategy.ModulateAlpha
                        },
                    horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.Start),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DmPill(
                        glyph = Glyph.AutoImmersive,
                        label = "自沉浸",
                        trailing = if (AerialSettings.autoImmersiveOn) "开" else "关",
                        focusRequester = dmAutoImmersive,
                        left = downTo,
                        right = dmSend,
                        down = downTo,
                        enabled = visible && !dmPanelOpen && !returningToPill && !controlCenterOpen && !restoreWindow,
                        retiring = retiring,
                        onFocusState = { focused -> dmFocused = focused },
                        onClick = { AerialSettings.chooseAutoImmersiveOn(!AerialSettings.autoImmersiveOn) },
                    )
                    DmPill(
                        glyph = Glyph.DanmuSend,
                        label = "发弹幕",
                        focusRequester = dmSend,
                        left = dmAutoImmersive,
                        right = dmSettings,
                        down = downTo,
                        enabled = visible && !dmPanelOpen && !returningToPill && !controlCenterOpen && !restoreWindow,
                        // 弹幕墙打开期间焦点在输入框, 按钮自身不持有焦点, 用 lit 保持白底高亮。
                        lit = showSend,
                        retiring = retiring,
                        onFocusState = { focused -> dmFocused = focused },
                        onClick = { if (dmRoomId != null) showSend = true },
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
                            right = dmToggle,
                            down = downTo,
                            enabled = visible && !dmPanelOpen && !returningToPill && !controlCenterOpen && !restoreWindow,
                            lit = dmPanelOpen,
                            retiring = retiring,
                            onFocusState = { focused -> dmFocused = focused },
                            onClick = { dmPanelOpen = true },
                        )
                    }
                    DmPill(
                        glyph = Glyph.DanmuToggle,
                        label = "弹幕",
                        trailing = if (AerialSettings.danmakuOn) "开" else "关",
                        focusRequester = dmToggle,
                        left = dmSettings,
                        right = rightNeighbor,
                        down = downTo,
                        enabled = visible && !dmPanelOpen && !returningToPill && !controlCenterOpen && !restoreWindow,
                        retiring = retiring,
                        // 焦点不在弹幕三按钮上(纯预览 / 选中控制中心胶囊)时常显文字填充;
                        // 另两颗弹幕持焦时收回窄条。底色高亮仍只随选中态, 不随文字常显。
                        labelAlways = !dmFocused,
                        // 撑满组内剩余宽度, 吃掉固定组宽右侧的空白; 持焦也不缩回, 避免聚焦后右侧裸空。
                        fillWidth = true,
                        onFocusState = { focused -> dmFocused = focused },
                        onClick = { AerialSettings.chooseDanmakuOn(!AerialSettings.danmakuOn) },
                    )
                }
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
                DmSectionTitle("静态弹幕")
                DanmakuBlockGrid(reqBlock, reqSpeed)
            }
        }

        // 浮层 Back 优先关闭; 打开时焦点直接落首个滑块。
        BackHandler(enabled = visible && dmPanelOpen) { dmPanelOpen = false }
        LaunchedEffect(visible, dmPanelOpen) {
            if (dmPanelOpen) {
                runCatching { dmPanelFirst.requestFocus() }
            }
        }

        DanmakuSendDialog(
            visible = visible && showSend,
            roomId = dmRoomId,
            onDismiss = { showSend = false },
        )
    }
}

/**
 * 静态弹幕可见性多选: 「顶部可见」「底部可见」两路独立开关, 可都选 / 选一个 / 都不选。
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
        Modifier.fillMaxWidth(),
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
    focusRequester: FocusRequester,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    Pressable(
        onClick = onClick,
        modifier = modifier,
        focusRequester = focusRequester,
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
                .clip(RoundedCornerShape(14.dp))
                .drawBehind { drawRect(bg) }
                .height(38.dp)
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            if (selected) GlyphIcon(Glyph.Check, fg, 16.dp)
            BasicText(label, style = Type.Callout.copy(color = fg))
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
    // 未选中也保留文字(图标+名字+后缀), 仅底色/高亮不抬; 用于常驻填充位(弹幕开关)。
    labelAlways: Boolean = false,
    // 撑满组内剩余宽度, 把固定组宽右侧的空白吃进胶囊自身(开关常驻填充位)。
    fillWidth: Boolean = false,
    onFocusState: (Boolean) -> Unit = {},
    onClick: () -> Unit,
) {
    // 退场外观冻结: 记住退场前是否持焦。退场段白底/宽度/文字/缩放随整体透明一起淡出,
    // 不可见后再摘焦恢复常态, 用户感知不到焦点变化; 节点仍不保留 canFocus, 避免退场段
    // 参与焦点重搜把卡片焦点抢走(悬空)。
    var heldFocused by remember { mutableStateOf(false) }
    val retiringState by rememberUpdatedState(retiring)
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
            // 持焦即记; 失焦时只有退场结束(!retiring)才清, 退场段保留退场前持焦态。
            heldFocused = if (focused) true else if (!retiringState) false else heldFocused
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
        val bg by animateColorAsState(
            if (active) Palette.Focus else Palette.FillStrong,
            tween(160, easing = Motion.EaseOut), label = "dm-pill-bg",
        )
        val fg = if (active) Palette.OnFocus else Color.White.copy(alpha = 0.9f)
        Row(
            Modifier
                .clip(RoundedCornerShape(999.dp))
                .background(bg, RoundedCornerShape(999.dp))
                .height(34.dp)
                .then(when {
                    fillWidth -> Modifier.fillMaxWidth()
                    active -> Modifier.width(DmPillSelectedWidth)
                    else -> Modifier
                })
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        ) {
            GlyphIcon(glyph, fg, 17.dp)
            // 未聚焦只留图标; 聚焦才补名字(与开关状态后缀)。labelAlways 的常驻填充位保留文字。
            // 名字与后缀合进同一文本节点, 同一段落内基线绝对一致, 避免两个 Text 分别居中造成错位。
            if (active || labelAlways) {
                val annotated = buildAnnotatedString {
                    withStyle(SpanStyle(color = fg)) { append(label) }
                    if (trailing != null) {
                        withStyle(SpanStyle(color = fg.copy(alpha = 0.6f))) { append(" $trailing") }
                    }
                }
                // 胶囊宽度固定, 文字禁止换行: 名字与后缀挤在一行, 超宽由居中裁剪兜底。
                BasicText(annotated, style = Type.Callout, softWrap = false, maxLines = 1)
            }
        }
    }
}
