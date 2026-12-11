package app.orchard.tv.ui.home

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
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
import app.orchard.tv.ui.components.Pressable
import app.orchard.tv.ui.theme.Palette
import app.orchard.tv.ui.theme.Type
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
private const val TRACK_DP = 30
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
    var showSend by remember { mutableStateOf(false) }

    // 房间号在 IO 线程解析; 短链跟随跳转, 不在主线程阻塞。
    LaunchedEffect(sourceUrl) {
        roomId = withContext(Dispatchers.IO) { DanmakuApi.resolveRoomId(sourceUrl) }
    }

    val onDanmaku: (DanmakuMsg) -> Unit = remember {
        { msg ->
            if (isBlocked(msg.mode, msg.color, msg.text)) return@remember
            val now = System.nanoTime()
            val track: Int
            val ttl: Long
            when (msg.mode) {
                2 -> { track = freeTrack(topFreeAt, now); ttl = 5_000 }
                3 -> { track = freeTrack(bottomFreeAt, now); ttl = 5_000 }
                else -> { track = freeTrack(rollFreeAt, now); ttl = 9_000 }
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

    BoxWithConstraints(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        val containerW = constraints.maxWidth.toFloat()
        entries.forEach { entry ->
            when (entry.mode) {
                2 -> FixedDm(entry, trackTop = true)
                3 -> FixedDm(entry, trackTop = false)
                else -> RollingDm(entry, containerW)
            }
        }
        // 右下角: 先放弹幕开关(预览界面直接可切, 不必进设置); 开启后再出现发送按钮。
        Column(
            Modifier.align(Alignment.BottomEnd),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (roomId != null) {
                Pressable(
                    onClick = { AerialSettings.chooseDanmakuOn(!AerialSettings.danmakuOn) },
                    modifier = Modifier,
                ) { state ->
                    Box(
                        Modifier
                            .padding(10.dp)
                            .background(Palette.Fill)
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                    ) {
                        BasicText(
                            if (AerialSettings.danmakuOn) "弹幕开" else "弹幕关",
                            style = Type.Headline.copy(color = if (state.focused) Palette.OnFocus else Palette.Label),
                        )
                    }
                }
            }
            if (AerialSettings.danmakuOn && roomId != null) {
                Pressable(
                    onClick = { showSend = true },
                    modifier = Modifier,
                ) { state ->
                    Box(
                        Modifier
                            .padding(10.dp)
                            .background(Palette.Fill)
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                    ) {
                        BasicText("发", style = Type.Headline.copy(color = if (state.focused) Palette.OnFocus else Palette.Label))
                    }
                }
            }
        }
    }
    DanmakuSendDialog(visible = showSend, roomId = roomId, onDismiss = { showSend = false })
}

/** 滚动弹幕: 右→左横穿, 轨道垂直排布。 */
@Composable
private fun RollingDm(entry: DmEntry, containerW: Float) {
    val density = LocalDensity.current
    val speed = AerialSettings.danmakuSpeed
    val fontSize = fontSizeSp(AerialSettings.danmakuFont)
    val alpha = opacityAlpha(AerialSettings.danmakuOpacity)
    val trackYPx = with(density) { (TOP_ROW + entry.track * TRACK_DP).dp.toPx() }
    var textW by remember { mutableStateOf(0f) }
    val anim = remember(entry.id) { Animatable(0f) }
    LaunchedEffect(entry.id) {
        anim.snapTo(0f)
        val dur = when (speed) { 1 -> 15_000; 3 -> 6_000; else -> 10_000 }
        anim.animateTo(1f, infiniteRepeatable(tween(dur, easing = LinearEasing), RepeatMode.Restart))
    }
    val x = lerp(containerW, -textW, anim.value)
    Box(Modifier.alpha(alpha).offset { IntOffset(x.roundToInt(), trackYPx.roundToInt()) }.padding(horizontal = 8.dp)) {
        BasicText(
            entry.text,
            style = TextStyle(
                color = dmColor(entry.color),
                fontSize = fontSize.sp,
                fontWeight = FontWeight.Medium,
                lineHeight = fontSize.sp,
            ),
            onTextLayout = { textW = it.size.width.toFloat() },
        )
    }
}

/** 顶部/底部固定弹幕: 停在对应轨道, 不滚动。 */
@Composable
private fun FixedDm(entry: DmEntry, trackTop: Boolean) {
    val density = LocalDensity.current
    val fontSize = fontSizeSp(AerialSettings.danmakuFont)
    val alpha = opacityAlpha(AerialSettings.danmakuOpacity)
    val trackYPx = with(density) {
        val row = if (trackTop) TOP_ROW + entry.track * TRACK_DP else TRACK_DP + entry.track * TRACK_DP
        row.dp.toPx()
    }
    Box(Modifier.alpha(alpha).offset { IntOffset(0, trackYPx.roundToInt()) }.padding(horizontal = 8.dp)) {
        BasicText(
            entry.text,
            style = TextStyle(
                color = dmColor(entry.color),
                fontSize = fontSize.sp,
                fontWeight = FontWeight.Medium,
            ),
        )
    }
}

// ---- 偏好档位映射 ----

private fun fontSizeSp(level: Int): Int = when (level) { 1 -> 14; 3 -> 22; else -> 18 }

private fun opacityAlpha(level: Int): Float = when (level) { 1 -> 0.55f; 3 -> 1f; else -> 0.8f }

private fun dmColor(color: Long): androidx.compose.ui.graphics.Color =
    runCatching { androidx.compose.ui.graphics.Color(color.toInt()) }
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
