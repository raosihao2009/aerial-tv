package app.orchard.tv.ui.home

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.orchard.tv.apps.danmaku.DanmakuClient
import app.orchard.tv.apps.danmaku.DanmakuListener
import app.orchard.tv.apps.danmaku.DanmakuMsg
import app.orchard.tv.apps.danmaku.DanmakuApi
import app.orchard.tv.settings.AerialSettings
import app.orchard.tv.system.DiagLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/** 一条已分配轨道的弹幕(Compose 层)。 */
private data class DmEntry(
    val id: Long,
    val text: String,
    val color: Long,
    val mode: Int,
    val track: Int,
    val bornAt: Long,
    val ttlMs: Long,
)

private const val ROLL_TRACKS = 6
private const val TOP_TRACKS = 2
private const val BOTTOM_TRACKS = 2
private const val TOP_ROW = 12

/**
 * 直播预览上的弹幕叠加层。接 [DanmakuClient] 收 B 站直播间弹幕, 按轨道分配后右→左滚动;
 * 顶部/底部弹幕固定停留。开关、速度、透明度、字号、屏蔽类型/屏蔽词全部读 [AerialSettings]。
 *
 * 发送入口在直播控制条; 未登录发送被拒绝。
 */
@Composable
fun DanmakuOverlay(sourceUrl: String?) {
    val entries = remember { mutableStateListOf<DmEntry>() }
    val clientRef = remember { mutableStateOf<DanmakuClient?>(null) }
    val rollFreeAt = remember { LongArray(ROLL_TRACKS) }
    val topFreeAt = remember { LongArray(TOP_TRACKS) }
    val bottomFreeAt = remember { LongArray(BOTTOM_TRACKS) }
    val nextId = remember { mutableLongStateOf(1L) }
    var roomId by remember { mutableStateOf<Long?>(null) }
    // 收到弹幕累计计数, 周期汇总到诊断日志, 用来区分"链路没推弹幕"还是"推了但没渲染"。
    val recvCount = remember { mutableLongStateOf(0L) }
    // 按 mode 累计: 0=其他/滚动, 1=滚动, 2=顶部固定, 3=底部固定。
    val modeRecv = remember { LongArray(4) }

    // 房间号在 IO 线程解析; 短链跟随跳转, 不在主线程阻塞。
    LaunchedEffect(sourceUrl) {
        roomId = withContext(Dispatchers.IO) { DanmakuApi.resolveRoomId(sourceUrl) }
    }

    val onDanmaku: (DanmakuMsg) -> Unit = remember {
        { msg ->
            recvCount.longValue++
            val mi = msg.mode.coerceIn(0, 3); modeRecv[mi]++
            if (isBlocked(msg.mode, msg.color, msg.text)) return@remember
            val now = System.nanoTime()
            val track: Int
            val ttl: Long
            when (msg.mode) {
                2 -> { track = freeTrack(topFreeAt, now); ttl = 5_000 }
                3 -> { track = freeTrack(bottomFreeAt, now); ttl = 5_000 }
                // 滚动弹幕存活时长对齐横穿动画时长: 动画跑完出屏即清理, 不能比动画短, 否则滚到一半被掐掉; 留 1s 余量给长文字完整出屏。
                else -> { track = freeTrack(rollFreeAt, now); ttl = (speedDuration(AerialSettings.danmakuSpeed) + 1_000).toLong() }
            }
            entries.add(
                DmEntry(
                    id = nextId.longValue++,
                    text = msg.text, color = msg.color, mode = msg.mode,
                    track = track, bornAt = now, ttlMs = ttl,
                )
            )
        }
    }

    DisposableEffect(roomId, AerialSettings.danmakuOn) {
        clientRef.value?.stop(); clientRef.value = null
        entries.clear()
        var client: DanmakuClient? = null
        if (AerialSettings.danmakuOn && roomId != null) {
            val rid = roomId
            val listener = object : DanmakuListener {
                override fun onDanmaku(msg: DanmakuMsg) = onDanmaku(msg)
                override fun onState(state: String) {}
            }
            client = DanmakuClient(rid!!, listener)
            clientRef.value = client
            client!!.start()
        }
        onDispose { client?.stop(); clientRef.value = null }
    }

    LaunchedEffect(AerialSettings.danmakuOn) {
        while (AerialSettings.danmakuOn) {
            val now = System.nanoTime()
            entries.removeAll { now - it.bornAt > it.ttlMs * 1_000_000L }
            delay(500)
        }
    }

    LaunchedEffect(AerialSettings.danmakuOn) {
        while (AerialSettings.danmakuOn) {
            DiagLog.i("弹幕汇总: 累计收到=${recvCount.longValue} 在屏=${entries.size} 滚动=${modeRecv[1]} 顶=${modeRecv[2]} 底=${modeRecv[3]} 其他=${modeRecv[0]}")
            delay(5000)
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        val containerW = constraints.maxWidth.toFloat()
        val containerH = constraints.maxHeight.toFloat()
        val dmDensity = LocalDensity.current
        LaunchedEffect(containerW, containerH) {
            DiagLog.i("弹幕渲染: 容器W=${containerW.toInt()} 容器H=${containerH.toInt()} density=${"%.2f".format(dmDensity.density)}")
        }
        // 显示区域: 弹幕只在纵向占比 area/100 的范围内排布轨道。
        val areaFraction = (AerialSettings.danmakuArea / 100f).coerceIn(0.1f, 1f)
        val availH = containerH * areaFraction
        val rollTrackH = availH / ROLL_TRACKS
        entries.forEach { entry ->
            when (entry.mode) {
                2 -> FixedDm(entry, trackTop = true, availH = availH)
                3 -> FixedDm(entry, trackTop = false, availH = availH)
                else -> RollingDm(entry, containerW, rollTrackH)
            }
        }
    }
}

/** 滚动弹幕: 右→左横穿, 轨道在可用区域内垂直均分排布。 */
@Composable
private fun RollingDm(entry: DmEntry, containerW: Float, trackHpx: Float) {
    val density = LocalDensity.current
    val speed = AerialSettings.danmakuSpeed
    val fontSize = fontSizeSp(AerialSettings.danmakuFont)
    val alpha = opacityAlpha(AerialSettings.danmakuOpacity)
    val trackYPx = with(density) { TOP_ROW.dp.toPx() } + entry.track * trackHpx
    var textW by remember { mutableStateOf(0f) }
    val anim = remember(entry.id) { Animatable(0f) }
    LaunchedEffect(entry.id) {
        anim.snapTo(0f)
        val dur = speedDuration(speed)
        // 单次横穿: 从右屏外滚到左屏外, 结束即由条目清理移除; 不再循环重复(循环会被看成同一条刷两遍)。
        anim.animateTo(1f, tween(dur, easing = LinearEasing))
    }
    val x = lerp(containerW, -textW, anim.value)
    Box(
        Modifier
            .alpha(alpha)
            .fillMaxWidth()
            .height(with(density) { trackHpx.toDp() })
            .offset { IntOffset(x.roundToInt(), trackYPx.roundToInt()) }
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        BasicText(
            entry.text,
            style = TextStyle(
                color = dmColor(entry.color),
                fontSize = fontSize.sp,
                fontWeight = FontWeight.Medium,
                // 行盒必须高于字号: 中文 descent 占约 0.2em, 行高压到 1.0 倍字号会把下半截裁掉。
                lineHeight = dmLineHeightSp(fontSize).sp,
                shadow = dmShadow(),
            ),
            onTextLayout = {
                if (textW <= 0f) DiagLog.i("弹幕滚动: 首条 textW=${it.size.width} 起点W=${containerW.toInt()} anim=${"%.2f".format(anim.value)} x=${x.roundToInt()}")
                textW = it.size.width.toFloat()
            },
        )
    }
}

/** 顶部/底部固定弹幕: 停在对应轨道, 不滚动; 轨道在可用区域内排上/下沿。 */
@Composable
private fun FixedDm(entry: DmEntry, trackTop: Boolean, availH: Float) {
    val density = LocalDensity.current
    val fontSize = fontSizeSp(AerialSettings.danmakuFont)
    val alpha = opacityAlpha(AerialSettings.danmakuOpacity)
    val trackCount = if (trackTop) TOP_TRACKS else BOTTOM_TRACKS
    val rowH = availH / trackCount
    val trackYPx = with(density) {
        val top = TOP_ROW.dp.toPx()
        if (trackTop) top + entry.track * rowH
        else availH - (entry.track + 1) * rowH
    }
    Box(
        Modifier
            .alpha(alpha)
            .offset { IntOffset(0, trackYPx.roundToInt()) }
            .height(with(density) { rowH.toDp() })
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            entry.text,
            style = TextStyle(
                color = dmColor(entry.color),
                fontSize = fontSize.sp,
                fontWeight = FontWeight.Medium,
                lineHeight = dmLineHeightSp(fontSize).sp,
                shadow = dmShadow(),
            ),
        )
    }
}

// ---- 偏好档位映射 ----

/** 字号百分比 50~200, 基准 18sp。 */
private fun fontSizeSp(pct: Int): Int = (18 * pct / 100f).roundToInt().coerceIn(9, 36)

/** 行高: 字号 1.3 倍, 给中文 descent 留余量, 避免行盒把下半截裁掉。 */
private fun dmLineHeightSp(fontSize: Int): Int = (fontSize * 1.3f).roundToInt()

/** 不透明度百分比 20~100 → alpha。 */
private fun opacityAlpha(pct: Int): Float = (pct / 100f).coerceIn(0.2f, 1f)

/** 黑色描边光晕: 四周均匀扩散的深色轮廓(对齐 BT 官方客户端), 亮画面上保证白/浅色字可读;
 *  不再用单方向偏移阴影, 避免文字右下拖一道影、左上侧露白边。 */
private fun dmShadow() = androidx.compose.ui.graphics.Shadow(
    color = androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.9f),
    offset = androidx.compose.ui.geometry.Offset(0f, 0f),
    blurRadius = 3.5f,
)

/** 速度 1~5: 极慢 16s → 极快 5s, 线性插值。 */
private fun speedDuration(level: Int): Int {
    val t = (level - 1) / 4f
    return (16_000 - t * 11_000).toInt()
}

private fun dmColor(color: Long): androidx.compose.ui.graphics.Color =
    runCatching {
        // B 站颜色是十进制 RGB(无 alpha 通道); 直接 Color(int) 会把高位当成 alpha, 白色弹幕变透明。
        // 取低 24 位 RGB, 补满 alpha。
        val rgb = color.toInt() and 0xFFFFFF
        androidx.compose.ui.graphics.Color(0xFF000000.toInt() or rgb)
    }
        .getOrDefault(androidx.compose.ui.graphics.Color.White)

private fun isBlocked(mode: Int, color: Long, text: String): Boolean {
    if (AerialSettings.danmakuBlockTop && mode == 2) return true
    if (AerialSettings.danmakuBlockBottom && mode == 3) return true
    if (AerialSettings.danmakuBlockColor && color != 0xFFFFFFL) return true
    return AerialSettings.danmakuBlockWords.any { it.isNotBlank() && text.contains(it, ignoreCase = true) }
}

/** 挑一条空闲轨道; 都忙就退回最近占用完的那条。 */
private fun freeTrack(freeAt: LongArray, now: Long): Int {
    var best = 0; var bestFree = Long.MAX_VALUE
    for (i in freeAt.indices) {
        if (freeAt[i] <= now) { freeAt[i] = now + 9_000_000_000L; return i }
        if (freeAt[i] < bestFree) { bestFree = freeAt[i]; best = i }
    }
    freeAt[best] = now + 9_000_000_000L
    return best
}

private fun lerp(from: Float, to: Float, fraction: Float): Float = from + (to - from) * fraction
