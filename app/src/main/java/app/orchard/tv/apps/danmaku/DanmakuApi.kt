package app.orchard.tv.apps.danmaku

import app.orchard.tv.apps.BiliAccount
import app.orchard.tv.apps.BiliLiveApi
import app.orchard.tv.system.DiagLog
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** 直播间地址正则: 完整 live.bilibili.com/<房间号>。 */
private val ROOM_REGEX = Regex("live\\.bilibili\\.com/(\\d+)")

/** 弹幕接入点: 一个 wss 主机 + 加密端口。 */
data class DanmuHost(val host: String, val wssPort: Int)

/** getDanmuInfo 返回的连接凭据: 握手鉴权 key + 可选主机列表。 */
data class DanmuInfo(val token: String, val hosts: List<DanmuHost>)

/** 发弹幕结果。 */
sealed class SendResult {
    object Success : SendResult()
    object NotLoggedIn : SendResult()
    data class Failure(val code: Int, val message: String) : SendResult()
}

/**
 * B 站直播弹幕的 HTTP 接口: 取连接凭据(getDanmuInfo)、发弹幕(msg/send)。
 * WebSocket 长连由 [DanmakuClient] 负责。请求头/匿名 buvid3/登录态复用 [BiliLiveApi]。
 */
object DanmakuApi {
    /**
     * 从直播间地址解析真实房间号。完整地址直接正则; 短链(b23.tv / bili23.cn / bili2233.cn)
     * 跟随 Location 跳转最多 4 跳再正则。纯 IO 调用, 勿在主线程跑。
     */
    fun resolveRoomId(url: String?): Long? {
        if (url.isNullOrBlank()) return null
        // H5 经 URLSearchParams 拼的 url 是百分号编码态; 后端/原生入口先解码, 正则与短链跳转才命中。
        val decoded = runCatching { java.net.URLDecoder.decode(url, "UTF-8") }.getOrDefault(url)
        ROOM_REGEX.find(decoded)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { return it }
        var loc: String? = decoded
        var hops = 0
        while (!loc.isNullOrBlank() && hops < 4) {
            val c = runCatching {
                (URL(loc).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false; connectTimeout = 8_000; readTimeout = 8_000
                }
            }.getOrNull() ?: break
            val next = c.getHeaderField("Location")
            c.disconnect()
            ROOM_REGEX.find(next ?: "")?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { return it }
            loc = next; hops++
        }
        return null
    }

    /** 拉弹幕配置: 鉴权 token 与 wss 主机列表; 失败返回 null(调用方走兜底主机)。 */
    fun danmuInfo(roomId: Long): DanmuInfo? = runCatching {
        // 旧版 /room/v1/Danmu/getConf: 新接口 xlive/.../getDanmuInfo 风控更严(实测 -352),
        // 旧接口对匿名/家庭网络均放行, 字段 host_server_list + token, 鉴权包与 ws 协议一致。
        val api = "https://api.live.bilibili.com/room/v1/Danmu/getConf?room_id=$roomId&platform=pc&player=web"
        val c = getConnection(api, referer = "https://live.bilibili.com/$roomId")
        c.connectTimeout = 8_000; c.readTimeout = 8_000
        val body = c.inputStream.bufferedReader().readText(); c.disconnect()
        val root = JSONObject(body)
        if (root.optInt("code", -1) != 0) {
            DiagLog.i("弹幕配置失败 room=$roomId code=${root.optInt("code")} msg=${root.optString("message")}")
            return@runCatching null
        }
        val data = root.optJSONObject("data") ?: return@runCatching null
        val token = data.optString("token", "")
        // 旧接口字段 host_server_list; 新接口 host_list 仅作兼容回退。
        val arr = data.optJSONArray("host_server_list") ?: data.optJSONArray("host_list")
        val hosts = mutableListOf<DanmuHost>()
        if (arr != null) for (i in 0 until arr.length()) {
            val h = arr.optJSONObject(i) ?: continue
            val host = h.optString("host", "")
            val port = h.optInt("wss_port", 443).takeIf { it > 0 } ?: 443
            if (host.isNotBlank()) hosts += DanmuHost(host, port)
        }
        if (hosts.isEmpty()) {
            val top = data.optString("host", "")
            if (top.isNotBlank()) hosts += DanmuHost(top, 443)
        }
        if (hosts.isEmpty()) hosts += DanmuHost("broadcastlv.chat.bilibili.com", 443)
        DiagLog.i("弹幕配置成功 room=$roomId hosts=${hosts.size} tokenLen=${token.length}")
        DanmuInfo(token, hosts)
    }.getOrNull()

    /**
     * 发一条弹幕。未登录直接返回 [SendResult.NotLoggedIn], 不发请求。
     * @param color 十进制 RGB 颜色, 默认白。
     */
    fun send(roomId: Long, msg: String, color: Long = 0xFFFFFFL): SendResult {
        if (!BiliAccount.loggedIn) { DiagLog.i("弹幕发送未登录 room=$roomId"); return SendResult.NotLoggedIn }
        val csrf = BiliAccount.csrf() ?: run { DiagLog.i("弹幕发送缺 csrf room=$roomId"); return SendResult.NotLoggedIn }
        val trimmed = msg.trim()
        if (trimmed.isEmpty()) return SendResult.Failure(-1, "空内容")
        DiagLog.i("弹幕发送 room=$roomId len=${trimmed.length}")
        return runCatching {
            val form = mapOf(
                "roomid" to roomId.toString(),
                "msg" to trimmed,
                "rnd" to System.currentTimeMillis().toString(),
                "color" to color.toString(),
                "mode" to "1",
                "fontsize" to "25",
                "csrf" to csrf,
                "csrf_token" to csrf,
                "bubble" to "0",
            )
            val c = getConnection("https://api.live.bilibili.com/msg/send", "POST", referer = "https://live.bilibili.com/$roomId")
            c.doOutput = true
            c.connectTimeout = 8_000; c.readTimeout = 8_000
            OutputStreamWriter(c.outputStream, Charsets.UTF_8).use { w ->
                w.write(form.entries.joinToString("&") { (k, v) ->
                    "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
                })
            }
            val code = c.responseCode
            val body = c.inputStream.bufferedReader().readText(); c.disconnect()
            val root = runCatching { JSONObject(body) }.getOrNull()
            val respCode = root?.optInt("code", code) ?: code
            val respMsg = root?.optString("message", "") ?: ""
            DiagLog.i("弹幕发送结果 http=$code code=$respCode msg=$respMsg body=${body.take(200)}")
            when {
                respCode == 0 -> SendResult.Success
                respCode == -101 -> SendResult.NotLoggedIn
                else -> SendResult.Failure(respCode, respMsg)
            }
        }.getOrElse {
            val frame = it.stackTrace.firstOrNull()?.let { st -> "${st.className}.${st.methodName}:${st.lineNumber}" } ?: ""
            DiagLog.i("弹幕发送异常: ${it.javaClass.simpleName} msg=${it.message} @ $frame")
            SendResult.Failure(-1, it.message ?: "网络错误")
        }
    }

    private fun getConnection(api: String, method: String = "GET", referer: String = "https://live.bilibili.com/"): HttpURLConnection {
        val c = URL(api).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36")
        c.setRequestProperty("Referer", referer)
        c.setRequestProperty("Origin", "https://live.bilibili.com")
        c.setRequestProperty("Cookie", BiliLiveApi.cookieHeader())
        return c
    }
}
