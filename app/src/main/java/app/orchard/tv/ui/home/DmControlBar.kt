package app.orchard.tv.ui.home

import androidx.compose.animation.core.tween
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.orchard.tv.apps.danmaku.DanmakuApi
import app.orchard.tv.settings.AerialSettings
import app.orchard.tv.ui.components.Pressable
import app.orchard.tv.ui.components.bubbleGlass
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
    downTo: FocusRequester? = null,
    rightNeighbor: FocusRequester? = null,
    trailingSlot: @Composable () -> Unit = {},
    onDmPanelChange: (Boolean) -> Unit = {},
    onShowSendChange: (Boolean) -> Unit = {},
) {
    var dmRoomId by remember(sourceUrl) { mutableStateOf<Long?>(null) }
    var dmPanelOpen by remember { mutableStateOf(false) }
    var showSend by remember { mutableStateOf(false) }
    val dmToggleReq = remember { FocusRequester() }
    val dmSettingsReq = remember { FocusRequester() }
    val dmSendReq = remember { FocusRequester() }
    val dmPanelFirst = remember { FocusRequester() }

    LaunchedEffect(sourceUrl) {
        dmRoomId = withContext(Dispatchers.IO) { DanmakuApi.resolveRoomId(sourceUrl) }
    }
    LaunchedEffect(dmPanelOpen) {
        onDmPanelChange(dmPanelOpen)
        if (!dmPanelOpen && visible) runCatching { dmSettingsReq.requestFocus() }
    }
    LaunchedEffect(showSend) { onShowSendChange(showSend) }

    Box(Modifier.fillMaxSize()) {
        // 顶部胶囊行: 仅 B 站流; 控制中心打开时与之一并隐藏。
        Row(
            Modifier
                .align(Alignment.TopEnd)
                .padding(top = 28.dp, end = 42.dp)
                .graphicsLayer {
                    alpha = when {
                        controlCenterOpen -> 0f
                        visible -> 1f
                        else -> 0f
                    }
                },
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (visible && danmakuLive) {
                DmPill(
                    glyph = Glyph.Switches,
                    label = "弹幕",
                    trailing = if (AerialSettings.danmakuOn) "开" else "关",
                    focusRequester = dmToggleReq,
                    right = dmSettingsReq,
                    down = downTo,
                    enabled = !dmPanelOpen,
                    onClick = { AerialSettings.chooseDanmakuOn(!AerialSettings.danmakuOn) },
                )
                DmPill(
                    glyph = Glyph.Sliders,
                    label = "弹幕设置",
                    focusRequester = dmSettingsReq,
                    left = dmToggleReq,
                    right = dmSendReq,
                    down = downTo,
                    enabled = !dmPanelOpen,
                    lit = dmPanelOpen,
                    onClick = { dmPanelOpen = true },
                )
                DmPill(
                    glyph = Glyph.Pencil,
                    label = "发弹幕",
                    focusRequester = dmSendReq,
                    left = dmSettingsReq,
                    right = rightNeighbor,
                    down = downTo,
                    enabled = !dmPanelOpen,
                    onClick = { if (dmRoomId != null) showSend = true },
                )
            }
            trailingSlot()
        }

        // 弹幕设置浮层: 气泡三角在窗口上边中点, 与窗口一体化亮边。
        if (visible && dmPanelOpen) {
            LaunchedEffect(Unit) { dmPanelFirst.requestFocus() }
            Column(
                Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 42.dp, bottom = 60.dp)
                    .width(260.dp)
                    .bubbleGlass(
                        corner = 20.dp,
                        tailHalf = 9.dp,
                        tailHeight = 12.dp,
                        tailOnTop = true,
                        tailAtCenter = true,
                        tailX = { 0.dp },
                    )
                    .padding(8.dp)
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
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
                    steps = 80,
                    onStep = { by -> AerialSettings.chooseDanmakuOpacity(AerialSettings.danmakuOpacity + by) },
                    onClick = {},
                )
                DmSectionTitle("字体大小")
                SliderRow(
                    glyph = Glyph.Av,
                    label = "字体大小",
                    level = (AerialSettings.danmakuFont - 50) / 150f,
                    value = "${AerialSettings.danmakuFont}%",
                    steps = 150,
                    onStep = { by -> AerialSettings.chooseDanmakuFont(AerialSettings.danmakuFont + by) },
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

        DanmakuSendDialog(
            visible = visible && showSend,
            roomId = dmRoomId,
            onDismiss = { showSend = false },
        )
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

/** 屏蔽单选网格: 两列两行, 四格等宽充满。 */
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
                        modifier = Modifier.weight(1f),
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
