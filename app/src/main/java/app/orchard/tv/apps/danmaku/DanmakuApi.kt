package app.orchard.tv.apps.danmaku

import app.orchard.tv.apps.BiliAccount
import app.orchard.tv.apps.BiliLiveApi
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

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
    /** 拉弹幕配置: 鉴权 token 与 wss 主机列表; 失败返回 null(调用方走兜底主机)。 */
    fun danmuInfo(roomId: Long): DanmuInfo? = runCatching {
        val api = "https://api.live.bilibili.com/xlive/web-room/v1/index/getDanmuInfo?id=$roomId"
        val c = getConnection(api)
        c.connectTimeout = 8_000; c.readTimeout = 8_000
        val body = c.inputStream.bufferedReader().readText(); c.disconnect()
        val root = JSONObject(body)
        if (root.optInt("code", -1) != 0) return@runCatching null
        val data = root.optJSONObject("data") ?: return@runCatching null
        val token = data.optString("token", "")
        val arr = data.optJSONArray("host_list")
        val hosts = mutableListOf<DanmuHost>()
        if (arr != null) for (i in 0 until arr.length()) {
            val h = arr.optJSONObject(i) ?: continue
            val host = h.optString("host", "")
            val port = h.optInt("wss_port", 443)
            if (host.isNotBlank()) hosts += DanmuHost(host, port)
        }
        if (hosts.isEmpty()) hosts += DanmuHost("broadcastlv.chat.bilibili.com", 443)
        DanmuInfo(token, hosts)
    }.getOrNull()

    /**
     * 发一条弹幕。未登录直接返回 [SendResult.NotLoggedIn], 不发请求。
     * @param color 十进制 RGB 颜色, 默认白。
     */
    fun send(roomId: Long, msg: String, color: Long = 0xFFFFFFL): SendResult {
        if (!BiliAccount.loggedIn) return SendResult.NotLoggedIn
        val csrf = BiliAccount.csrf() ?: return SendResult.NotLoggedIn
        val trimmed = msg.trim()
        if (trimmed.isEmpty()) return SendResult.Failure(-1, "空内容")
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
            val c = getConnection("https://api.live.bilibili.com/msg/send", "POST")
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
            when {
                respCode == 0 -> SendResult.Success
                respCode == -101 -> SendResult.NotLoggedIn
                else -> SendResult.Failure(respCode, respMsg)
            }
        }.getOrElse { SendResult.Failure(-1, it.message ?: "网络错误") }
    }

    private fun getConnection(api: String, method: String = "GET"): HttpURLConnection {
        val c = URL(api).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36")
        c.setRequestProperty("Referer", "https://live.bilibili.com/")
        c.setRequestProperty("Origin", "https://www.bilibili.com")
        c.setRequestProperty("Cookie", BiliLiveApi.cookieHeader())
        return c
    }
}
