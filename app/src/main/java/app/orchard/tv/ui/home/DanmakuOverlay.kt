package app.orchard.tv.ui.home

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.orchard.tv.apps.danmaku.DanmakuClient
import app.orchard.tv.apps.danmaku.DanmakuListener
import app.orchard.tv.apps.danmaku.DanmakuMsg
import app.orchard.tv.apps.danmaku.DanmakuApi
import app.orchard.tv.apps.danmaku.Emote
import app.orchard.tv.settings.AerialSettings
import app.orchard.tv.system.DiagLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import android.graphics.BitmapFactory
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.roundToInt

/** 一条已分配轨道的弹幕(Compose 层)。 */
private data class DmEntry(
    val id: Long,
    val text: String,
    val color: Long,
    val mode: Int,
    val fontSize: Int,
    val track: Int,
    val bornAt: Long,
    val ttlMs: Long,
    val emotes: Map<String, Emote> = emptyMap(),
    /** 房间(room)大表情: 占两轨避让, 选轨占连续双槽。 */
    val bigEmote: Boolean = false,
)

/** 弹幕图文混排片段: 纯文本段 / 表情段。 */
private sealed class DmSegment {
    data class TextSeg(val text: String) : DmSegment()
    data class EmoteSeg(val emote: Emote) : DmSegment()
}

/** 按触发词把弹幕文本切成图文片段; 触发词按长度降序匹配, 避免短词先切吃掉长词。 */
private fun splitDmText(text: String, emotes: Map<String, Emote>): List<DmSegment> {
    if (emotes.isEmpty()) return listOf(DmSegment.TextSeg(text))
    val keys = emotes.keys.sortedByDescending { it.length }
    val out = mutableListOf<DmSegment>()
    var rest = text
    while (rest.isNotEmpty()) {
        var hitKey: String? = null
        var hitIdx = -1
        for (k in keys) {
            val i = rest.indexOf(k)
            if (i >= 0 && (hitIdx < 0 || i < hitIdx)) { hitIdx = i; hitKey = k }
        }
        if (hitKey == null) { out.add(DmSegment.TextSeg(rest)); break }
        if (hitIdx > 0) out.add(DmSegment.TextSeg(rest.substring(0, hitIdx)))
        out.add(DmSegment.EmoteSeg(emotes[hitKey]!!))
        rest = rest.substring(hitIdx + hitKey.length)
    }
    return out
}

// 滚动轨分配容量上限; 实际轨数按可用区高能容几条行盒动态取(对齐 B站/西瓜: 区域从顶向下, 轨高固定不压扁)。
// 上限 10: 春晚量级火爆直播间全区域要能铺满多行, 不被常数压成一两行。
private const val ROLL_TRACKS = 10
// 固定弹幕每条占独立轨(不叠压); 预留 4 槽, 超出才退回最早释放轨。
private const val TOP_TRACKS = 4
private const val BOTTOM_TRACKS = 4
private const val TOP_ROW = 10

/**
 * 直播预览上的弹幕叠加层。接 [DanmakuClient] 收 B 站直播间弹幕, 按轨道分配后右→左滚动;
 * 顶部/底部弹幕固定停留。开关、速度、透明度、字号、屏蔽类型/屏蔽词全部读 [AerialSettings]。
 *
 * 发送入口在直播控制条; 未登录发送被拒绝。
 */
@Composable
fun DanmakuOverlay(sourceUrl: String?, active: Boolean, ready: Boolean) {
    val entries = remember { mutableStateListOf<DmEntry>() }
    val clientRef = remember { mutableStateOf<DanmakuClient?>(null) }
    // 播放器活跃闸门(决定 ws 连/断): 播放器存在、非待机壁纸态、有源才保持长连; 播放器释放/离台/
    // 销毁/切源间隙 active=false, 立即停连清弹幕, 弹幕生命周期与播放器绑定, 不在后台或空画面留孤儿连接。
    val activeRef = remember { mutableStateOf(true) }
    activeRef.value = active
    // 画面就绪闸门(决定弹幕是否上屏): 切房/重载加载期(frameShown=false 或 loading=true)收到的弹幕不上屏,
    // 避免新直播间画面还在缓冲、弹幕已经先飘出来。ready 经 holder 读, 供 remember 闭包实时取最新值。
    val readyRef = remember { mutableStateOf(true) }
    readyRef.value = ready
    val rollFreeAt = remember { LongArray(ROLL_TRACKS) }
    val topFreeAt = remember { LongArray(TOP_TRACKS) }
    val bottomFreeAt = remember { LongArray(BOTTOM_TRACKS) }
    // 当前滚动轨数(按可用区动态算), 供收弹幕分配轨号时读取; 避免分配到不画的轨而丢弹幕。
    val rollTrackCountRef = remember { mutableIntStateOf(ROLL_TRACKS) }
    val nextId = remember { mutableLongStateOf(1L) }
    var roomId by remember { mutableStateOf<Long?>(null) }
    // 收到弹幕累计计数, 周期汇总到诊断日志, 用来区分"链路没推弹幕"还是"推了但没渲染"。
    val recvCount = remember { mutableLongStateOf(0L) }
    // 按 mode 累计: 0=其他, 1=滚动(1/2/3/6), 2=顶部固定(5), 3=底部固定(4)。
    val modeRecv = remember { LongArray(4) }
    // 被屏蔽词/类型/彩色规则挡下的弹幕计数(不计入在屏), 用来区分"链路没推"还是"规则挡了"。
    val blockedCount = remember { mutableLongStateOf(0L) }
    // 被闸门(播放器不活跃/画面未就绪)挡下、未上屏的弹幕计数; 用来区分"真漏"还是"窗口期丢弃"。
    val gateDrop = remember { mutableLongStateOf(0L) }
    // 被去重指纹挡下的弹幕计数; 与闸门/屏蔽分开, 定位"用户弹幕是否被重复判定误杀"。
    val dedupDrop = remember { mutableLongStateOf(0L) }
    // 实际加入在屏列表(上屏成功)的弹幕计数; 与累计收到对照算出漏斗净上屏数。
    val addedCount = remember { mutableLongStateOf(0L) }
    // 最近弹幕指纹(uid|text) → 纳秒时间戳, 挡 ws 重连/重复帧导致的同一条重复上屏。
    val seen = remember { mutableStateMapOf<String, Long>() }

    // 房间号在 IO 线程解析; 短链跟随跳转, 不在主线程阻塞。
    LaunchedEffect(sourceUrl) {
        roomId = withContext(Dispatchers.IO) { DanmakuApi.resolveRoomId(sourceUrl) }
    }

    val onDanmaku: (DanmakuMsg) -> Unit = remember {
        { msg ->
            recvCount.longValue++
            // 播放器不活跃或画面未就绪时丢弃弹幕, 不上屏; 链路是否保持连接由 active 闸门管。
            if (!activeRef.value || !readyRef.value) { gateDrop.longValue++; return@remember }
            // B 站协议: 1/2/3/6=滚动, 4=固定底部, 5=固定顶部; 其余归其他。
            val mi = when (msg.mode) { 5 -> 2; 4 -> 3; 1 -> 1; else -> 0 }
            modeRecv[mi]++
            // 去重指纹: 统一用 Client 解析的 dmKey(id_str 优先, 退 uid|text, 再退 rnd); 空键不参与去重。
            val fp = msg.dmKey.ifEmpty { null }
            val nowNano = System.nanoTime()
            if (fp != null) {
                seen.entries.removeAll { nowNano - it.value > 60_000_000_000L }
                if (seen.containsKey(fp)) { dedupDrop.longValue++; return@remember }
                seen[fp] = nowNano
            }
            if (isBlocked(msg.mode, msg.color, msg.text)) { blockedCount.longValue++; return@remember }
            // 房间(room)大表情: 顶/底/滚动轨均占连续双槽避让; 通用(official)已降为一类行盒高度, 按普通弹幕一轨避让。
            val bigEmote = msg.emotes.values.any { it.category == "room" }
            // 在屏 room 大表情占用的轨(含双槽邻轨), 普通条目选轨主动避让。
            val bigTracks = entries.filter { it.bigEmote }.flatMap { setOf(it.track, it.track + 1) }.toSet()
            val now = System.nanoTime()
            val track: Int
            val ttl: Long
            when {
                // 顶/底固定弹幕对齐 B 站停留 10 秒(纳秒占用窗 + ttl ms)。
                msg.mode == 5 -> { track = freeTrack(topFreeAt, now, now + 10_000_000_000L, TOP_TRACKS, if (bigEmote) 2 else 1, bigTracks); ttl = 10_000 }
                msg.mode == 4 -> { track = freeTrack(bottomFreeAt, now, now + 10_000_000_000L, BOTTOM_TRACKS, if (bigEmote) 2 else 1, bigTracks); ttl = 10_000 }
                // 滚动弹幕: 动画时长按横穿距离(容器宽+字宽)自适应; 兜底 ttl 留足长文字与卡顿余量,
                // 不能比动画短, 否则滚到一半被定时清理掐掉。
                else -> {
                    val dur = speedDuration(AerialSettings.danmakuSpeed)
                    // room 大表情占连续双槽避让(对齐顶/底固定轨与 H5 口径), 邻轨 best+1 同步锁到同一释放时刻,
                    // 避免后到普通弹幕 8ms 内排进邻轨、同速横穿压到表情; 普通条目仍单槽。
                    track = freeTrack(rollFreeAt, now, now + dur * 1_000_000L, rollTrackCountRef.intValue, if (bigEmote) 2 else 1, bigTracks)
                    ttl = (dur * 2 + 2_000).toLong()
                }
            }
            entries.add(
                DmEntry(
                    id = nextId.longValue++,
                    text = msg.text, color = msg.color, mode = msg.mode, fontSize = msg.fontSize,
                    track = track, bornAt = now, ttlMs = ttl, emotes = msg.emotes, bigEmote = bigEmote,
                )
            )
            addedCount.longValue++
        }
    }

    DisposableEffect(roomId, AerialSettings.danmakuOn, active) {
        clientRef.value?.stop(); clientRef.value = null
        entries.clear()
        // 轨位占用表随旧房一并复位: 残留旧房未来释放时间会让新房首条被判到后部忙轨, 纵向漂到中部。
        rollFreeAt.fill(0); topFreeAt.fill(0); bottomFreeAt.fill(0)
        var client: DanmakuClient? = null
        if (AerialSettings.danmakuOn && roomId != null && active) {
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

    // 播放器转入不活跃或画面未就绪(切房、原地重载、缓冲挂起、离台、待机)时清掉在屏旧弹幕, 不留残留。
    LaunchedEffect(active, ready) {
        if (!active || !ready) entries.clear()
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
            val snap = clientRef.value?.packetSnapshot()
            // 在屏占用了几条不同滚动轨: 用来区分"只排了一行(轨占用=1)"还是"多行叠在一起看着像一行"。
            val rollTracksOn = entries.filter { it.mode != 5 && it.mode != 4 }.map { it.track }.distinct().size
            DiagLog.i("弹幕汇总: 累计收到=${recvCount.longValue} 上屏=${addedCount.longValue} 闸门丢弃=${gateDrop.longValue} 去重丢弃=${dedupDrop.longValue} 屏蔽=${blockedCount.longValue} 在屏=${entries.size} 滚动轨=${rollTracksOn} 滚动=${modeRecv[1]} 顶=${modeRecv[2]} 底=${modeRecv[3]} 其他=${modeRecv[0]} 包=${snap?.first ?: 0} 解压失败=${snap?.second ?: 0} 链路=${snap?.third.orEmpty()}")
            delay(5000)
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val containerW = constraints.maxWidth.toFloat()
        val containerH = constraints.maxHeight.toFloat()
        val dmDensity = LocalDensity.current
        // 显示区域: 纵向均分 5 分区, 档位累计 n 个分区(自上而下); 滚动轨只在可用区内排, 跨底边的行盒整条不上屏。
        val parts = areaPartitions(AerialSettings.danmakuArea)
        val availH = availBottomPx(containerH, AerialSettings.danmakuArea)
        // 字号基准: 一个分区高的 1/3; 行盒 1.3 倍; 轨高固定行盒, 不随可用区压扁。
        val baseFsPx = fontSizePx(25, AerialSettings.danmakuFont, containerH)
        val linePx = dmLineHeightPx(baseFsPx)
        // 轨数 = 可用区高能容的整行盒数, 夹在 1~ROLL_TRACKS; 末条行盒整体落在可用区内才计入。
        val rollTracks = (availH / linePx).toInt().coerceIn(1, ROLL_TRACKS)
        val rollRowDp = with(dmDensity) { linePx.toDp() }
        val fixedRowDp = with(dmDensity) { linePx.toDp() }
        rollTrackCountRef.intValue = rollTracks
        DiagLog.i("弹幕渲染: 容器W=${containerW.toInt()} 容器H=${containerH.toInt()} 字号=${AerialSettings.danmakuFont}% 基准Fs=${baseFsPx.toInt()}px 分区=$parts 可用H=${availH.toInt()} 滚动轨数=$rollTracks 行盒=${linePx.toInt()}px")
        // 按轨分组: 纵向位置全部交给 Column 槽位流决定, 不再用 offset 纵向位移。
        // 部分 TV 固件 offset 的 y 偏移不介入布局摆放(盒 top 恒 0), 多轨叠在同一行, 顶/底固定轨
        // 也被压在顶部显不出来; 槽位由布局测量摆放, 固件无关。
        val rollEntries = entries.filter { it.mode != 5 && it.mode != 4 }
        val topEntries = entries.filter { it.mode == 5 }
        val bottomEntries = entries.filter { it.mode == 4 }

        // 滚动轨: 轨数按可用区动态取, 槽高=行盒; 显式顶对齐(不继承父 Box 默认居中), 轨道组从画面顶部向下排,
        // 区域底部留白, 不随 area 拉大而整体居中。
        Column(Modifier.fillMaxWidth().align(Alignment.TopStart)) {
            for (t in 0 until rollTracks) {
                val slotEntries = rollEntries.filter { it.track == t }
                val slotHasBig = slotEntries.any { it.bigEmote }
                // 被上一条 big 占用为邻槽的轨: 不重复占位(高度 0), 避免双槽被拆成两个 67 空盒叠高。
                val occupiedByBigNeighbor = rollEntries.any { it.bigEmote && it.track + 1 == t }
                if (occupiedByBigNeighbor) continue
                // 关键: 槽位盒高度即传给子级的 maxHeight 约束。big 槽给双槽总高(2×行盒), 否则子级在 67
                // 约束空间内被 required 撑出的内容垂直居中(实测 rootTop=-18, 中心 34=67/2), 上半截被裁。
                val slotRowDp = if (slotHasBig) rollRowDp * 2 else rollRowDp
                var loggedSlot by remember(t) { mutableStateOf(false) }
                Box(
                    Modifier.fillMaxWidth().height(slotRowDp).onGloballyPositioned { c ->
                        if (!loggedSlot) {
                            loggedSlot = true
                            DiagLog.i("弹幕槽位: track=$t 轨数=$rollTracks 槽rootTop=${c.boundsInRoot().top.toInt()} 槽h=${c.size.height} big=$slotHasBig")
                        }
                    },
                    // 普通条目贴槽顶; big 条目自身盒撑满双槽并在其内垂直居中。避免普通条目在双槽高内被居中下沉到第二排。
                    contentAlignment = Alignment.TopStart,
                ) {
                    slotEntries.forEach { e ->
                        key(e.id) {
                            RollingDm(e, containerW, containerH, availH, linePx, rollTracks,
                                onDone = { id -> entries.removeAll { it.id == id } },
                                onTrackFree = { tr, releaseAt -> rollFreeAt[tr] = releaseAt }
                            )
                        }
                    }
                }
            }
        }
        // 顶部固定: 贴容器顶(留 TOP_ROW 前导, 对齐 H5), 独立轨不叠压, 从上至下排。
        Column(Modifier.fillMaxWidth().align(Alignment.TopCenter).padding(top = TOP_ROW.dp)) {
            for (t in 0 until TOP_TRACKS) {
                val slotEntries = topEntries.filter { it.track == t }
                val slotHasBig = slotEntries.any { it.bigEmote }
                // 被上一条 big 占用为邻槽的轨: 不重复占位(高度 0), 避免双槽被拆成两个单行盒叠高。
                val occupiedByBigNeighbor = topEntries.any { it.bigEmote && it.track + 1 == t }
                if (occupiedByBigNeighbor) continue
                var loggedTop by remember(t) { mutableStateOf(false) }
                Box(
                    Modifier.fillMaxWidth().height(if (slotHasBig) fixedRowDp * 2 else fixedRowDp).onGloballyPositioned { c ->
                        if (!loggedTop) {
                            loggedTop = true
                            DiagLog.i("弹幕顶槽: track=$t 槽rootTop=${c.boundsInRoot().top.toInt()} 槽h=${c.size.height} big=$slotHasBig")
                        }
                    },
                    contentAlignment = Alignment.Center,
                ) {
                    slotEntries.forEach { e ->
                        key(e.id) { FixedDm(e, trackTop = true, containerH = containerH) }
                    }
                }
            }
        }
        // 底部固定: 贴容器底, 独立轨不叠压; 槽位倒序映射(track0 落最底槽), 不被空槽顶到中部。
        Column(Modifier.fillMaxWidth().align(Alignment.BottomCenter)) {
            for (t in 0 until BOTTOM_TRACKS) {
                val slotTrack = BOTTOM_TRACKS - 1 - t
                val slotEntries = bottomEntries.filter { it.track == slotTrack }
                val slotHasBig = slotEntries.any { it.bigEmote }
                val occupiedByBigNeighbor = bottomEntries.any { it.bigEmote && it.track + 1 == slotTrack }
                if (occupiedByBigNeighbor) continue
                var loggedBot by remember(slotTrack) { mutableStateOf(false) }
                Box(
                    Modifier.fillMaxWidth().height(if (slotHasBig) fixedRowDp * 2 else fixedRowDp).onGloballyPositioned { c ->
                        if (!loggedBot) {
                            loggedBot = true
                            DiagLog.i("弹幕底槽: track=$slotTrack 槽rootTop=${c.boundsInRoot().top.toInt()} 槽h=${c.size.height} big=$slotHasBig")
                        }
                    },
                    contentAlignment = Alignment.Center,
                ) {
                    slotEntries.forEach { e ->
                        key(e.id) { FixedDm(e, trackTop = false, containerH = containerH) }
                    }
                }
            }
        }
    }
}

/** 滚动弹幕: 右→左横穿, 轨道在可用区域内垂直均分排布。 */
@Composable
private fun RollingDm(
    entry: DmEntry,
    containerW: Float,
    containerH: Float,
    availH: Float,
    trackHpx: Float,
    rollTracks: Int,
    onDone: (Long) -> Unit,
    onTrackFree: (Int, Long) -> Unit,
) {
    val density = LocalDensity.current
    val speed = AerialSettings.danmakuSpeed
    val fontSize = fontSizePx(entry.fontSize, AerialSettings.danmakuFont, containerH)
    val alpha = opacityAlpha(AerialSettings.danmakuOpacity)
    val track = entry.track.coerceIn(0, rollTracks - 1)
    // 滚动弹幕顶边对齐可用区 0(与 H5 一致, 不再加顶部前导偏移), 避免整条轨道被下挤一排。
    val trackYPx = track * trackHpx
    // 槽位(基准行盒)整体落在可用区内才显示; room 大表情占双槽, 按双槽总高判定, 避免末轨双槽下半截落出可用区。
    val occupyHpx = if (entry.bigEmote) trackHpx * 2f else trackHpx
    val inBounds = trackYPx + occupyHpx <= availH + 0.5f
    var textW by remember { mutableStateOf(0f) }
    val anim = remember(entry.id) { Animatable(0f) }
    // 诊断采样: 前 10 条 + 每 10 条; 盒坐标/图文对齐打点只在条目首帧定位时打一次, 不随滚动每帧重复取 bounds、拼串、写日志。
    val sample = entry.id <= 10 || entry.id % 10L == 0L
    var loggedBox by remember(entry.id) { mutableStateOf(false) }
    var loggedText by remember(entry.id) { mutableStateOf(false) }
    var loggedRow by remember(entry.id) { mutableStateOf(false) }
    if (sample) {
        DiagLog.i("弹幕滚动几何: id=${entry.id} track=$track 轨高=${trackHpx.toInt()}px Y=${trackYPx.toInt()}px 可用H=${availH.toInt()} density=${"%.2f".format(density.density)} fsPx=${fontSize.toInt()}")
    }
    // 字宽 measure 出来后再启动横穿: 否则终点按 0 宽度算, 文字会贴在边缘停住。
    LaunchedEffect(entry.id, textW) {
        if (textW <= 0f) return@LaunchedEffect
        anim.snapTo(0f)
        val baseDur = speedDuration(speed)
        // 横穿距离 = 容器宽 + 字宽; 长文字按比例延长时长, 避免被固定速度拉快后半截贴边挤出。
        val dur = (baseDur * (containerW + textW) / containerW).toInt().coerceAtLeast(baseDur)
        // 同轨错峰复用: 车头走过(字宽 + 安全间距)对应距离后即让出同轨, 短弹幕很快放回; 长字占整轨自然占满。
        val gapPx = 40f
        val lead = dur * (textW + gapPx) / (containerW + textW)
        val freeAt = System.nanoTime() + (lead * 1_000_000).toLong()
        onTrackFree(track, freeAt)
        // 滚动大表情只占上轨: 下轨不锁邻槽, 放开给普通弹幕错峰复用(水平安全距沿用同轨 40px 领先窗)。
        // 单次横穿: 从右屏外滚到左屏外, 结束即由条目清理移除; 不再循环重复(循环会被看成同一条刷两遍)。
        // 滚动弹幕统一右→左, 对齐 BT 主观感(不再按 mode=4 做反向)。
        anim.animateTo(1f, tween(dur, easing = LinearEasing))
        onDone(entry.id)
    }
    // 纵向位置由外层槽位流决定, 这里只留横向横穿动画(graphicsLayer 只刷绘制层)。
    // 此前纵向 Y 也放在 offset/translationY, 部分 TV 固件上层位移未合入布局盒, 多轨叠在同一行看着像只显一行。
    // 根因: 槽位盒高度即传给子级的 maxHeight 约束; 若槽位只给单行盒高 67, requiredHeight 撑出的 103 表情
    // 会在 67 约束空间内被垂直居中(实测 rootTop=-18, 中心 34=67/2), 上半截探出 bounds 被裁。槽位盒已按
    // big 双槽总高放开约束, 根盒/Row 在此约束内撑高, clip=false 仅兜底防合成层裁切。
    // 占位/根盒/Row 高: big 占双槽总高(2×行盒), 表情在双槽内垂直居中; 普通条目单行盒。
    val slotHpx = if (entry.bigEmote) trackHpx * 2f else trackHpx
    // 表情/内容实际高(打点参照): big 2×字号, 普通行盒。
    val contentHpx = if (entry.bigEmote) fontSize * 2f else trackHpx
    val slotHDp = with(density) { slotHpx.toDp() }
    Box(
        Modifier
            .fillMaxWidth()
            .requiredHeight(slotHDp)
            .alpha(alpha)
            .graphicsLayer {
                translationX = lerp(containerW, -textW, anim.value)
                clip = false
            }
            .onGloballyPositioned { c ->
                if (!loggedBox && sample) {
                    loggedBox = true
                    val b = c.boundsInRoot()
                    DiagLog.i("弹幕盒坐标: id=${entry.id} track=$track 期望Y=${trackYPx.toInt()} 盒rootTop=${b.top.toInt()} 盒h=${c.size.height} 盒w=${c.size.width} big=${entry.bigEmote} slotH=${slotHpx.toInt()} contentH=${contentHpx.toInt()}")
                }
            },
        // big 表情在双槽总高内垂直居中(上下各留余量, 不探顶被裁); 普通条目行盒内居中。
        contentAlignment = Alignment.CenterStart,
    ) {
        if (inBounds) {
            // 图文混排: 文本片段 + 表情片段; 整行宽度由 Row 布局测量, 驱动横穿终点与错峰占用。
            // Row 按双槽高撑高; big 在双槽内垂直居中, 普通条目行盒内居中。
            Row(
                Modifier
                    .requiredHeight(slotHDp)
                    .onGloballyPositioned {
                        textW = it.size.width.toFloat()
                        if (!loggedRow && sample) {
                            loggedRow = true
                            DiagLog.i("弹幕Row: id=${entry.id} big=${entry.bigEmote} rowH=${it.size.height} rowW=${it.size.width} rowTop=${it.boundsInRoot().top.toInt()} slotH=${slotHpx.toInt()} contentH=${contentHpx.toInt()}")
                        }
                    },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                splitDmText(entry.text, entry.emotes).forEach { seg ->
                    when (seg) {
                        is DmSegment.TextSeg -> DmText(
                            text = seg.text,
                            color = dmColor(entry.color),
                            fontSizePx = fontSize,
                            lineHeightPx = dmLineHeightPx(fontSize),
                            density = density,
                            modifier = Modifier.onGloballyPositioned { c ->
                                if (!loggedText && sample) {
                                    loggedText = true
                                    val b = c.boundsInRoot()
                                    DiagLog.i("弹幕图文对齐: id=${entry.id} seg=text rootTop=${b.top.toInt()} h=${c.size.height} center=${(b.top + c.size.height / 2).toInt()}")
                                }
                            })
                        is DmSegment.EmoteSeg -> EmoteImage(seg.emote, fontSize, trackHpx, density, entry.id, Modifier.align(Alignment.CenterVertically))
                    }
                }
            }
        }
    }
}

/** 表情图: 内存缓存 URL→Bitmap, 异步加载; 未解码前占位等宽, 避免布局宽度跳变。 */
private val emoteBitmapCache = mutableMapOf<String, ImageBitmap>()

private suspend fun loadEmoteBitmap(url: String): ImageBitmap? = withContext(Dispatchers.IO) {
    runCatching {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 6_000; conn.readTimeout = 6_000
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36")
        conn.setRequestProperty("Referer", "https://live.bilibili.com/")
        val bytes = conn.inputStream.use { it.readBytes() }
        conn.disconnect()
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
    }.getOrNull()
}

@Composable
private fun EmoteImage(emote: Emote, fontPx: Float, lineHpx: Float, density: androidx.compose.ui.unit.Density, entryId: Long, modifier: Modifier = Modifier) {
    // 房间(room)大表情: 高度取字号两倍; 系统小黄脸(system)/通用(official)跟随行盒(1.3 字号)。
    val bigEmote = emote.category == "room"
    val hPx = if (bigEmote) fontPx * 2f else lineHpx
    var bmp by remember(emote.url) { mutableStateOf(emoteBitmapCache[emote.url]) }
    LaunchedEffect(emote.url) {
        if (bmp == null) bmp = loadEmoteBitmap(emote.url)?.also { emoteBitmapCache[emote.url] = it }
    }
    val cached = bmp
    // 宽高比优先用解码后位图实际尺寸, 素材声明 width/height 兜底; 避免声明尺寸不准导致盒比例错、
    // Fit 居中后四周留白、贴纸看起来变矮变小。
    val ratio = when {
        cached != null && cached.width > 0 && cached.height > 0 -> cached.height.toFloat() / cached.width
        emote.width > 0 && emote.height > 0 -> emote.height.toFloat() / emote.width
        else -> 1f
    }
    val sizeDp = with(density) { hPx.toDp() }
    val wDp = if (ratio > 0f) sizeDp / ratio else sizeDp
    var loggedEmote by remember(entryId) { mutableStateOf(false) }
    var loggedPlace by remember(entryId) { mutableStateOf(false) }
    // 槽位盒已按 big 双槽总高放开 maxHeight 约束, 这里 required 尺寸在约束内测量(不超约束即不触发压缩居中)。
    val sizeModifier = if (bigEmote) {
        Modifier.requiredWidth(wDp).requiredHeight(sizeDp)
    } else {
        Modifier.width(wDp).height(sizeDp)
    }
    // 外部(RowScope)显式对齐 modifier 拼在尺寸 modifier 之后, 覆盖 Row 默认 crossAxis 对齐基准。
    val placedModifier = sizeModifier.then(modifier)
    if (cached != null) {
        // 盒由外层 sizeModifier 锁死尺寸与摆放(占位 Spacer 同 modifier 实测 rootTop=0); Image 只在盒内
        // fillMaxSize 绘制, 不参与外层测量。直接把 required 尺寸挂在 Image 上时, 其 intrinsic 测量会把
        // 盒位置带到单轨行盒(67)内居中(实测 rootTop=-18), 包一层固定盒后沿用占位阶段的摆放位置。
        Box(placedModifier.onGloballyPositioned { c ->
            if (!loggedEmote) {
                loggedEmote = true
                val b = c.boundsInRoot()
                // 全量打点: 类别/触发词/分支/声明与位图实际宽高/盒高, 真机对照是否有 room 被误判 official、位图比例是否失真。
                DiagLog.i("弹幕图文对齐: id=$entryId seg=emote cat=${emote.category} uniq=${emote.unique} big=$bigEmote cached=ok hPx=${hPx.toInt()} fs=${fontPx.toInt()} lineH=${lineHpx.toInt()} decl=${emote.width}x${emote.height} bmp=${cached.width}x${cached.height} ratio=${"%.2f".format(cached.width.toFloat() / cached.height.coerceAtLeast(1))} rootTop=${b.top.toInt()} box=${c.size.width}x${c.size.height} center=${(b.top + c.size.height / 2).toInt()} url=${emote.url}")
            }
        }) {
            Image(cached, contentDescription = null, contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize())
        }
    } else {
        Spacer(placedModifier.onGloballyPositioned { c ->
            if (!loggedPlace) {
                loggedPlace = true
                val b = c.boundsInRoot()
                // 占位阶段打点: 位图未解码先放 Spacer, 记录占位盒高/rootTop, 与到位后 rootTop 对照, 定位首帧负偏移发生在哪一层。
                DiagLog.i("弹幕emote占位: id=$entryId cat=${emote.category} big=$bigEmote cached=null hPx=${hPx.toInt()} 占位盒=${c.size.width}x${c.size.height} rootTop=${b.top.toInt()}")
            }
        })
    }
}

/** 顶部/底部固定弹幕: 停在对应轨道, 不滚动; 顶部贴容器顶, 底部贴容器底(不再落在可用区底)。 */
@Composable
private fun FixedDm(entry: DmEntry, trackTop: Boolean, containerH: Float) {
    val density = LocalDensity.current
    val fontSize = fontSizePx(entry.fontSize, AerialSettings.danmakuFont, containerH)
    val alpha = opacityAlpha(AerialSettings.danmakuOpacity)
    // 固定轨轨高=行盒(不随可用区压扁); 顶部贴顶留前导, 底部贴容器底。
    val rowH = dmLineHeightPx(fontSize)
    val trackYPx = with(density) {
        val top = TOP_ROW.dp.toPx()
        if (trackTop) top + entry.track * rowH
        else containerH - (entry.track + 1) * rowH
    }
    var loggedBox by remember(entry.id) { mutableStateOf(false) }
    var loggedText by remember(entry.id) { mutableStateOf(false) }
    Box(
        Modifier
            .fillMaxSize()
            .alpha(alpha)
            .padding(horizontal = 8.dp)
            .onGloballyPositioned { c ->
                // 固定弹幕总量小(顶2/底2), 首帧定位打一次盒坐标, 便于真机对照底轨条目盒 root top 是否贴底。
                if (!loggedBox) {
                    loggedBox = true
                    val b = c.boundsInRoot()
                    DiagLog.i("固定弹幕盒坐标: id=${entry.id} mode=${entry.mode} track=${entry.track} 期望Y=${trackYPx.toInt()} 盒rootTop=${b.top.toInt()} 盒h=${c.size.height} 盒w=${c.size.width}")
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            splitDmText(entry.text, entry.emotes).forEach { seg ->
                when (seg) {
                    is DmSegment.TextSeg -> DmText(
                        text = seg.text,
                        color = dmColor(entry.color),
                        fontSizePx = fontSize,
                        lineHeightPx = dmLineHeightPx(fontSize),
                        density = density,
                        modifier = Modifier.onGloballyPositioned { c ->
                            if (!loggedText) {
                                loggedText = true
                                val b = c.boundsInRoot()
                                DiagLog.i("弹幕图文对齐: id=${entry.id} seg=text rootTop=${b.top.toInt()} h=${c.size.height} center=${(b.top + c.size.height / 2).toInt()}")
                            }
                        })
                    is DmSegment.EmoteSeg -> EmoteImage(seg.emote, fontSize, rowH, density, entry.id)
                }
            }
        }
    }
}

// ---- 偏好档位映射 ----

// 纵向均分 5 个分区; 档位 10/25/50/75/100 分别累计 1/2/3/4/5 个分区(自上而下)。
private const val PARTITIONS = 5

/** 字高基准: 100% 中字取一个分区高的 1/5(partH = H/5, 即 H/25), 随 B 站字号档/用户百分比缩放, 区间夹取。 */
private fun fontSizePx(biliSize: Int, pct: Int, containerH: Float): Float {
    val partH = containerH / PARTITIONS
    val px = partH / 5f * (biliSize / 25f) * pct / 100f
    return px.coerceIn(12f, 64f)
}

/** 行高(px): 字号 1.3 倍, 给中文 descent 留余量, 避免行盒把下半截裁掉。 */
private fun dmLineHeightPx(fontPx: Float): Float = fontPx * 1.3f

/** 自绘弹幕文本: 八方向偏移叠实心黑边再填字色, 对齐 H5/B 站弹幕轮廓; 不走 Paint.STROKE 轮廓,
 *  规避部分固件硬件加速下文字描边不渲染的问题; BasicText 的 Shadow 只有模糊投影, 画不出实心边。 */
@Composable
private fun DmText(
    text: String,
    color: Color,
    fontSizePx: Float,
    lineHeightPx: Float,
    density: androidx.compose.ui.unit.Density,
    modifier: Modifier = Modifier,
) {
    val measurer = rememberTextMeasurer()
    val style = TextStyle(
        color = color,
        fontSize = with(density) { (fontSizePx / density.density).sp },
        fontWeight = FontWeight.Medium,
        lineHeight = with(density) { (lineHeightPx / density.density).sp },
    )
    val layout = remember(measurer, text, fontSizePx, lineHeightPx) {
        measurer.measure(text, style = style, softWrap = false)
    }
    // 黑边偏移量 ≈0.0225em: 八方向各叠一层黑色填充, 再原位填字色; 与 H5 八方向 0.0225em 实心边同口径(减半后)。
    val o = fontSizePx * 0.0225f
    val boxW = with(density) { layout.size.width.toDp() }
    val boxH = with(density) { layout.size.height.toDp() }
    Canvas(modifier = modifier.then(Modifier.width(boxW).height(boxH))) {
        val dirs = listOf(
            Offset(-o, -o), Offset(-o, 0f), Offset(-o, o),
            Offset(0f, -o),                 Offset(0f, o),
            Offset(o, -o),  Offset(o, 0f), Offset(o, o),
        )
        for (d in dirs) drawText(textLayoutResult = layout, color = Color.Black, topLeft = d)
        drawText(textLayoutResult = layout, color = color)
    }
}

/** 显示区域档位 → 累计分区数: 10→1, 25→2, 50→3, 75→4, 100→5。 */
private fun areaPartitions(area: Int): Int = when (area) {
    10 -> 1
    25 -> 2
    50 -> 3
    75 -> 4
    else -> PARTITIONS
}

/** 可用区底边(px): 顶部起累计 n 个分区; 固定弹幕不受分区影响。 */
private fun availBottomPx(containerH: Float, area: Int): Float =
    containerH / PARTITIONS * areaPartitions(area)

/** 不透明度百分比 20~100 → alpha。 */
private fun opacityAlpha(pct: Int): Float = (pct / 100f).coerceIn(0.2f, 1f)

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
    if (AerialSettings.danmakuBlockTop && mode == 5) return true
    if (AerialSettings.danmakuBlockBottom && mode == 4) return true
    if (AerialSettings.danmakuBlockColor && color != 0xFFFFFFL) return true
    return AerialSettings.danmakuBlockWords.any { it.isNotBlank() && text.contains(it, ignoreCase = true) }
}

/**
 * 挑一条空闲轨道; 都忙就退回最早释放的那条。
 * 轨道占用到 [releaseAt](该轨最后一条出屏时刻) 才释放, 不再固定锁 9s:
 * 快档早释放避免误占, 慢档晚释放避免同轨两条叠压。
 * [slots]=2 给大表情条目: 要连续两条都空闲, 选中后相邻轨一并锁到同一释放时刻。
 */
private fun freeTrack(freeAt: LongArray, now: Long, releaseAt: Long, trackCount: Int, slots: Int = 1, occupied: Set<Int> = emptySet()): Int {
    // 空闲轨优先挑最靠上(轨号最小)的, 新弹幕从顶部往下贴顶铺满; 全部忙时才退回最早释放忙轨兜底。
    // [occupied] = 当前在屏 room 大表情占用的轨(含其双槽邻轨): 普通条目主动避让, 不挤进 big 轨,
    // 避免同轨混合后外层双槽槽把普通条目垂直居中下沉到第二排。
    var idle = -1
    var busy = 0; var busyFree = Long.MAX_VALUE
    for (i in 0 until trackCount) {
        if (i in occupied) continue
        val f = freeAt[i]
        if (f <= now) {
            if (slots == 2) {
                if (idle < 0 && i + 1 < trackCount && freeAt[i + 1] <= now) idle = i
            } else if (idle < 0) idle = i
        } else if (f < busyFree) { busyFree = f; busy = i }
    }
    // 全被 big 占用锁死(极端低轨)才退回最早释放忙轨, 不主动挤进 big 轨。
    if (idle < 0 && busy in occupied) {
        for (i in 0 until trackCount) { if (freeAt[i] < busyFree) { busyFree = freeAt[i]; busy = i } }
    }
    val best = if (idle >= 0) idle else busy
    freeAt[best] = releaseAt
    if (slots == 2 && best + 1 < trackCount) freeAt[best + 1] = releaseAt
    val reused = idle >= 0
    DiagLog.i("弹幕轨分配: ${if (reused) "空轨复用" else "满轨退回"}=$best slots=$slots 各轨ms=[${freeAt.joinToString(",") { (it / 1_000_000).toString() }}] nowMs=${now / 1_000_000}")
    return best
}

private fun lerp(from: Float, to: Float, fraction: Float): Float = from + (to - from) * fraction
