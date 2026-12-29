package app.orchard.tv.apps.danmaku

import android.os.Handler
import android.os.Looper
import app.orchard.tv.apps.BiliAccount
import app.orchard.tv.apps.BiliLiveApi
import app.orchard.tv.system.DiagLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.TimeUnit
import java.util.zip.Inflater

/** 弹幕接收回调, 一律切到主线程派发。 */
interface DanmakuListener {
    fun onDanmaku(msg: DanmakuMsg)
    /** 连接状态: open / closed / error, 供 UI 展示。 */
    fun onState(state: String)
}

/**
 * B 站直播弹幕 WebSocket 长连。
 *
 * 协议: getDanmuInfo 拿 token 与主机 → wss `/sub` 握手 → 5 秒内发鉴权包 → 每 30 秒心跳;
 * 消息体按 Version 解压(protover=2 走 zlib), OP=5 弹幕包递归拆帧后解析 DANMU_MSG。
 * 匿名可拉弹幕(昵称被服务端打码); 发弹幕走 [DanmakuApi.send]。
 *
 * 断线自动重连; [stop] 后不再连。
 */
class DanmakuClient(
    private val roomId: Long,
    private val listener: DanmakuListener,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())
    private val http: OkHttpClient = OkHttpClient.Builder()
        // 不开 WebSocket 协议层 ping: B 站弹幕服务端只认应用层 OP=2 心跳, 不回 RFC6455 pong,
        // 协议 ping 等到 20s 收不到 pong 会被 OkHttp 误判断连, 陷入重连循环一直收不到弹幕。
        // 保活完全交给下方 startHeartbeat 的应用层心跳; 连接真正断开由 TCP/onFailure 回调感知。
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)
        .build()

    private var ws: WebSocket? = null
    private var stopped = false
    // 重连幂等: onFailure/onClosed 可能先后触发, 防止并发建出双 ws 导致同一条弹幕被派两次。
    @Volatile private var reconnecting = false
    private var heartbeat: Timer? = null
    private var metaLogged = false
    // 链路诊断: 各 OP 包计数、解压失败数、全量 cmd 分布(含 DANMU_MSG), 用来区分"服务端没推/解压丢包/推了被忽略"。
    private val opCount = IntArray(9)
    private var op5Fail = 0
    // 整帧长度/JSON 解析失败计数(坏帧被跳过、残余包体未能继续拆), 与解压失败分开统计。
    private var parseFail = 0
    // DANMU_MSG 解析漏斗: info 缺失 / 文本为空 各自计数, 与解压失败分开, 供定位"用户弹幕掉在哪段"。
    private var dmNoInfo = 0
    private var dmEmptyText = 0
    private val cmdCount = LinkedHashMap<String, Int>()

    // 订阅降级看门狗: 握手成功不等于订阅生效。高人气房连上后若长期零 DANMU_MSG, 判定当前节点
    // 只推轻量在线人数流, 轮换到下一个 comet 节点重连; 低人气房本来就可能没弹幕, 不参与换节点。
    private var hosts: List<DanmuHost> = emptyList()
    private var hostIndex = 0
    private var connectedAt = 0L
    private var authCode = -1
    private var dmCount = 0
    private var lastOnline = 0
    private var rotateCount = 0
    private var watchdog: Timer? = null

    /** 取链路诊断快照: OP=5 包数, 解压失败, 诊断串(op 分布 + 全量 cmd 计数, 逗号拼接)。 */
    fun packetSnapshot(): Triple<Int, Int, String> {
        val op = opCount.withIndex().filter { it.value > 0 }.joinToString(",") { "op${it.index}=${it.value}" }
        val cmd = cmdCount.entries.joinToString(",") { "${it.key}:${it.value}" }
        return Triple(opCount[5], op5Fail, "op[$op] cmd[$cmd] parse=$parseFail noInfo=$dmNoInfo emptyText=$dmEmptyText")
    }

    fun start() {
        stopped = false
        scope.launch { connectWithRetry() }
    }

    private suspend fun connectWithRetry() {
        while (!stopped) {
            val info = DanmakuApi.danmuInfo(roomId)
            val fresh = info?.hosts.orEmpty()
            if (fresh.isNotEmpty()) hosts = fresh
            // 取凭据失败也用兜底主机直连; 鉴权 key 为空服务端会踢, 下一轮再补。
            val token = info?.token ?: ""
            val list = hosts.ifEmpty { listOf(DanmuHost("broadcastlv.chat.bilibili.com", 443)) }
            var connected = false
            var tried = 0
            while (!stopped && tried < list.size) {
                val h = list[hostIndex % list.size]
                if (open(h.host, h.wssPort, token)) { connected = true; break }
                hostIndex++; tried++
            }
            if (connected) return
            if (stopped) return
            delay(5_000)
        }
    }

    private fun open(host: String, port: Int, token: String): Boolean {
        val url = "wss://$host:$port/sub"
        val request = Request.Builder().url(url).build()
        // 建连前先关掉残留旧 ws, 避免两条长连并存重复派发。
        runCatching { ws?.close(1000, "leave") }
        return try {
            ws = http.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    DiagLog.i("弹幕 ws 已握手 room=$roomId 主机=$host")
                    connectedAt = System.currentTimeMillis()
                    authCode = -1; dmCount = 0; lastOnline = 0
                    sendAuth(token)
                    startHeartbeat()
                    startWatchdog()
                    notifyState("open")
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    handlePayload(bytes.toByteArray())
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    DiagLog.i("弹幕 ws 失败: ${t.message}")
                    notifyState("error")
                    scheduleReconnect()
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    notifyState("closed")
                    scheduleReconnect()
                }
            })
            true
        } catch (e: Exception) {
            DiagLog.i("弹幕 ws 建连异常: ${e.message}")
            false
        }
    }

    private fun scheduleReconnect() {
        if (stopped) return
        if (reconnecting) return
        reconnecting = true
        stopWatchdog(); stopHeartbeat()
        ws = null
        scope.launch {
            delay(5_000)
            reconnecting = false
            if (!stopped) connectWithRetry()
        }
    }

    /** 鉴权包: 握手 5 秒内发出。帧头 Version=1(认证包正文不压缩), body 内 protover=2 标记后续弹幕包走 zlib。 */
    private fun sendAuth(token: String) {
        val uid = BiliAccount.uid?.toLongOrNull() ?: 0L
        val auth = JSONObject()
            .put("uid", uid)
            .put("roomid", roomId)
            .put("protover", 2)
            .put("buvid", BiliLiveApi.buvid3())
            .put("platform", "web")
            .put("type", 2)
            .put("clientver", "1.14.3")
            .put("key", token)
        val body = auth.toString().toByteArray(Charsets.UTF_8)
        sendFrame(7, 1, body)
    }

    private fun startHeartbeat() {
        stopHeartbeat()
        heartbeat = Timer("danmaku-heartbeat", true)
        heartbeat?.scheduleAtFixedRate(object : TimerTask() {
            override fun run() { sendFrame(2, 1, ByteArray(0)) }
        }, 30_000L, 30_000L)
    }

    private fun stopHeartbeat() {
        heartbeat?.cancel(); heartbeat = null
    }

    /** 订阅降级看门狗: 周期检查当前节点是否真的推弹幕流。 */
    private fun startWatchdog() {
        stopWatchdog()
        watchdog = Timer("danmaku-watchdog", true)
        watchdog?.scheduleAtFixedRate(object : TimerTask() {
            override fun run() { evalSubscription() }
        }, 15_000L, 15_000L)
    }

    private fun stopWatchdog() {
        watchdog?.cancel(); watchdog = null
    }

    private fun evalSubscription() {
        if (stopped || ws == null) return
        // 鉴权被拒(code 非 0)直接视为订阅失败, 换节点。
        if (authCode != -1 && authCode != 0) {
            DiagLog.i("弹幕订阅失败换节点 room=$roomId code=$authCode dm=$dmCount online=$lastOnline")
            rotateAndReconnect(); return
        }
        val elapsed = System.currentTimeMillis() - connectedAt
        // 高人气房连上后长期零 DANMU_MSG, 说明当前节点只推轻量在线人数流, 轮换 comet 节点;
        // 低人气房本身可能就没弹幕, 不参与换节点, 避免把正常冷清房连断。
        if (elapsed >= 25_000 && dmCount == 0 && lastOnline >= 500) {
            DiagLog.i("弹幕订阅降级换节点 room=$roomId online=$lastOnline elapsed=${elapsed}ms 节点=${hosts.getOrNull(hostIndex % hosts.size)?.host ?: "兜底"}")
            rotateAndReconnect()
        }
    }

    /** 关闭当前连接并轮换到下一节点重连; 一圈轮完不再自动换, 保持现状等断线重连。 */
    private fun rotateAndReconnect() {
        if (stopped) return
        if (reconnecting) return
        reconnecting = true
        stopWatchdog(); stopHeartbeat()
        runCatching { ws?.close(1000, "resubscribe") }
        ws = null
        rotateCount++
        val n = hosts.size.coerceAtLeast(1)
        hostIndex = (hostIndex + 1) % n
        if (rotateCount > n) {
            // 一圈轮完仍无弹幕: 复位计数, 不再自动轮换, 等下一次真实断线再走重连。
            rotateCount = 0
            hostIndex = 0
        }
        scope.launch {
            delay(2_000)
            reconnecting = false
            if (!stopped) connectWithRetry()
        }
    }

    private fun sendFrame(op: Int, version: Int, body: ByteArray) {
        val frame = buildFrame(op, version, body)
        runCatching { ws?.send(ByteString.of(*frame)) }
    }

    private fun buildFrame(op: Int, version: Int, body: ByteArray): ByteArray {
        val buf = ByteBuffer.allocate(16 + body.size).order(ByteOrder.BIG_ENDIAN)
        buf.putInt(16 + body.size); buf.putShort(16.toShort()); buf.putShort(version.toShort())
        buf.putInt(op); buf.putInt(0)
        buf.put(body)
        return buf.array()
    }

    /** 切包: 按 packet length 循环拆完整帧。 */
    private fun handlePayload(bytes: ByteArray) {
        if (stopped) return
        var off = 0
        while (off + 16 <= bytes.size) {
            val len = intAt(bytes, off)
            if (len <= 0 || off + len > bytes.size) { parseFail++; break }
            val ver = shortAt(bytes, off + 6)
            val op = intAt(bytes, off + 8)
            val body = bytes.copyOfRange(off + 16, off + len)
            if (op in 0..8) opCount[op]++
            when (op) {
                5 -> parseDanmuBody(body, ver)
                8 -> {
                    val code = runCatching {
                        JSONObject(String(body, Charsets.UTF_8)).optInt("code", -1)
                    }.getOrNull()
                    authCode = code ?: -1
                    DiagLog.i("弹幕鉴权回复 room=$roomId code=$code")
                }
                3 -> {
                    val online = if (body.size >= 4) intAt(body, 0) else -1
                    lastOnline = online.coerceAtLeast(0)
                    DiagLog.i("弹幕心跳回复 room=$roomId 人气=$online")
                }
            }
            off += len
        }
    }

    /** OP=5: 外层 zlib 解压后递归拆帧; 内层 body 直接是 JSON。 */
    private fun parseDanmuBody(body: ByteArray, outerVer: Int) {
        if (outerVer == 2) {
            val inflated = zlibInflate(body)
            if (inflated == null) { op5Fail++; return }
            handlePayload(inflated)
            return
        }
        parseJson(String(body, Charsets.UTF_8))
    }

    private fun parseJson(text: String) {
        val root = runCatching { JSONObject(text) }.getOrNull() ?: run { parseFail++; return }
        dispatch(root)
    }

    private fun intAt(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 24) or ((b[off + 1].toInt() and 0xFF) shl 16) or
            ((b[off + 2].toInt() and 0xFF) shl 8) or (b[off + 3].toInt() and 0xFF)

    private fun shortAt(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

    private fun dispatch(root: JSONObject) {
        if (stopped) return
        val cmd = root.optString("cmd", "")
        cmdCount[cmd] = (cmdCount[cmd] ?: 0) + 1
        if (!cmd.startsWith("DANMU_MSG")) return
        val info = root.optJSONArray("info") ?: run { dmNoInfo++; return }
        val text = info.opt(1)?.toString().orEmpty()
        if (text.isEmpty()) { dmEmptyText++; return }
        dmCount++
        val author: JSONArray? = info.optJSONArray(2)
        val uid = author?.optLong(0, 0L) ?: 0L
        val uname = author?.optString(1, "").orEmpty()
        // 现代结构: info[0] 为元信息数组 [进度, mode, 字号, 颜色, ...];
        // info[3] 多为空数组、info[4] 为另一个属性数组, 不能直接当颜色/mode。
        val meta = info.optJSONArray(0)
        val color: Long
        val mode: Int
        val fontSize: Int
        val dmId: Long
        if (meta != null) {
            mode = meta.optInt(1, 1)
            color = meta.optLong(3, 0xFFFFFFL)
            fontSize = meta.optInt(2, 25).coerceIn(12, 64)
            dmId = meta.optLong(7, 0L)
        } else {
            mode = info.optInt(4, 1)
            color = info.optLong(3, 0xFFFFFFL)
            fontSize = 25
            dmId = 0L
        }
        // extra 解析: id_str 去重指纹 + 表情素材。emots/大表情对象不按下标: 遍历 info[0] 全列表,
        // 哪个元素能解析出大表情对象(含 url+unique)或 emots 就用哪个(索引随版本漂移, 写死 13/15 会漏)。
        var idStr = ""
        val emotes = mutableMapOf<String, Emote>()
        if (meta != null) {
            for (ei in 0 until meta.length()) {
                val holder = meta.opt(ei) as? JSONObject ?: continue
                // 附加对象: emots(一类系统小黄脸表) 与 emoticon(二三类大表情对象) 都可能包在 extra JSON 字符串里。
                var emotsObj = holder.optJSONObject("emots")
                var emoticonObj = holder.optJSONObject("emoticon")
                val extraStr = holder.optString("extra", "")
                if (!extraStr.isNullOrBlank()) {
                    runCatching {
                        val ex = JSONObject(extraStr)
                        if (ex.optString("id_str", "").isNotBlank()) idStr = ex.optString("id_str", "")
                        if (emotsObj == null) emotsObj = ex.optJSONObject("emots")
                        if (emoticonObj == null) emoticonObj = ex.optJSONObject("emoticon")
                    }
                }
                if (emotsObj != null) {
                    val keys = emotsObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val eo = emotsObj.optJSONObject(k) ?: continue
                        val eu = eo.optString("url", "")
                        if (eu.isBlank()) continue
                        val uniq = eo.optString("emotion_unique", eo.optString("emoticon_unique", ""))
                        val em = Emote(httpsUrl(eu), eo.optInt("width", 60), eo.optInt("height", 60), uniq, k, category = emoticonCategory(uniq))
                        emotes[k] = em
                        // 双索引: 回推文本是 unique(official_/room_) 时, 按触发词查不到, 补一条 unique 键兜底。
                        if (uniq.isNotBlank()) emotes[uniq] = em
                    }
                }
                // 二三类大表情对象(official/room): extra.emoticon, 字段 emoticon_unique/url/width/height/text。
                if (emoticonObj != null) {
                    val u = emoticonObj.optString("url", "")
                    if (u.isNotBlank()) {
                        val uniq = emoticonObj.optString("emoticon_unique", emoticonObj.optString("emotion_unique", ""))
                        val trig = emoticonObj.optString("text", "")
                        val em = Emote(httpsUrl(u), emoticonObj.optInt("width", 60), emoticonObj.optInt("height", 60), uniq, trig.ifBlank { uniq }, category = emoticonCategory(uniq))
                        if (uniq.isNotBlank()) emotes[uniq] = em
                        if (trig.isNotBlank()) emotes[trig] = em
                    }
                }
                // 大表情对象: 直接带 url 与 unique(official/room 大表情), 不包在 extra 字符串里(顶层兜底)。
                // 实测素材对象无 text 字段, 回推文本 text 是触发词, 补触发词键供渲染匹配。
                val u = holder.optString("url", "")
                if (u.isNotBlank()) {
                    val uniq = holder.optString("emoticon_unique", holder.optString("emotion_unique", ""))
                    val em = Emote(httpsUrl(u), holder.optInt("width", 60), holder.optInt("height", 60), uniq, text.ifBlank { uniq }, category = emoticonCategory(uniq))
                    if (uniq.isNotBlank()) emotes[uniq] = em
                    if (text.isNotBlank()) emotes[text] = em
                }
            }
        }
        val rnd = if (meta != null) meta.optLong(5, 0L) else 0L
        // 去重指纹: 优先 id_str 唯一 id; 登录用户退 uid|text; 匿名退随机 rnd; 都缺留空不挡。
        val dmKey = when {
            idStr.isNotBlank() -> "i:$idStr"
            uid > 0L -> "u:$uid|$text"
            rnd != 0L -> "r:$rnd"
            else -> ""
        }
        if (meta != null && !metaLogged) {
            metaLogged = true
            DiagLog.i("弹幕解析: info0=${meta.toString()} text=${text.take(12)}")
        }
        if (text.startsWith("official_") || text.startsWith("room_")) {
            // 取证打点: 遍历 info 全部下标(不只 meta=info[0]), 收集带素材嫌疑(url/emoticon/emots/emoji)的对象原文,
            // 定位素材挂在哪个下标/字段(官方端能成图证明帧里有素材)。
            val probe = StringBuilder()
            for (i in 0 until info.length()) {
                val el = info.opt(i)
                if (el is JSONObject) {
                    val s = el.toString()
                    if (s.contains("url", true) || s.contains("emoticon", true) ||
                        s.contains("emots", true) || s.contains("emoji", true)) {
                        probe.append('[').append(i).append(']').append(s).append(" || ")
                    }
                }
            }
            DiagLog.i("emote-probe: text=${text.take(60)} emotes=${emotes.keys.joinToString(",")} probe=$probe")
        }
        main.post { if (!stopped) listener.onDanmaku(DanmakuMsg(uid, uname, text, color, mode, fontSize, dmId, dmKey, emotes)) }
    }

    private fun zlibInflate(input: ByteArray): ByteArray? = runCatching {
        val inf = Inflater(false)
        inf.setInput(input)
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        while (!inf.finished()) {
            val n = inf.inflate(buf)
            if (n <= 0) break
            out.write(buf, 0, n)
        }
        inf.end(); out.toByteArray()
    }.getOrNull()

    private fun notifyState(state: String) {
        main.post { listener.onState(state) }
    }

    fun stop() {
        stopped = true
        stopWatchdog(); stopHeartbeat()
        runCatching { ws?.close(1000, "leave") }
        ws = null
        scope.cancel()
    }
}
