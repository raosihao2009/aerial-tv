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
    private val cmdCount = LinkedHashMap<String, Int>()

    /** 取链路诊断快照: OP=5 包数, 解压失败, 诊断串(op 分布 + 全量 cmd 计数, 逗号拼接)。 */
    fun packetSnapshot(): Triple<Int, Int, String> {
        val op = opCount.withIndex().filter { it.value > 0 }.joinToString(",") { "op${it.index}=${it.value}" }
        val cmd = cmdCount.entries.joinToString(",") { "${it.key}:${it.value}" }
        return Triple(opCount[5], op5Fail, "op[$op] cmd[$cmd]")
    }

    fun start() {
        stopped = false
        scope.launch { connectWithRetry() }
    }

    private suspend fun connectWithRetry() {
        while (!stopped) {
            val info = DanmakuApi.danmuInfo(roomId)
            val hosts = info?.hosts.orEmpty()
            // 取凭据失败也用兜底主机直连; 鉴权 key 为空服务端会踢, 下一轮再补。
            val token = info?.token ?: ""
            var connected = false
            for (h in hosts.ifEmpty { listOf(DanmuHost("broadcastlv.chat.bilibili.com", 443)) }) {
                if (stopped) return
                if (open(h.host, h.wssPort, token)) { connected = true; break }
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
                    sendAuth(token)
                    startHeartbeat()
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
        stopHeartbeat()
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
            if (len <= 0 || off + len > bytes.size) break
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
                    DiagLog.i("弹幕鉴权回复 room=$roomId code=$code")
                }
                3 -> {
                    val online = if (body.size >= 4) intAt(body, 0) else -1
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
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return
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
        val info = root.optJSONArray("info") ?: return
        val text = info.opt(1)?.toString().orEmpty()
        if (text.isEmpty()) return
        val author: JSONArray? = info.optJSONArray(2)
        val uid = author?.optLong(0, 0L) ?: 0L
        val uname = author?.optString(1, "").orEmpty()
        // 现代结构: info[0] 为元信息数组 [进度, mode, 字号, 颜色, ...];
        // info[3] 多为空数组、info[4] 为另一个属性数组, 不能直接当颜色/mode。
        val meta = info.optJSONArray(0)
        val color: Long
        val mode: Int
        val fontSize: Int
        if (meta != null) {
            mode = meta.optInt(1, 1)
            color = meta.optLong(3, 0xFFFFFFL)
            fontSize = meta.optInt(2, 25).coerceIn(12, 64)
        } else {
            mode = info.optInt(4, 1)
            color = info.optLong(3, 0xFFFFFFL)
            fontSize = 25
        }
        if (meta != null && !metaLogged) {
            metaLogged = true
            DiagLog.i("弹幕解析: info0=${meta.toString()} text=${text.take(12)}")
        }
        main.post { if (!stopped) listener.onDanmaku(DanmakuMsg(uid, uname, text, color, mode, fontSize)) }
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
        stopHeartbeat()
        runCatching { ws?.close(1000, "leave") }
        ws = null
        scope.cancel()
    }
}
