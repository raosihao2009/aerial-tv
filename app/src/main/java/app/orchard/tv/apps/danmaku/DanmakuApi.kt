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
     * @param dmType 弹幕类型: 0 普通弹幕(默认); 1 表情包弹幕(official/room 大表情)。
     * 大表情只发 unique 还不够, 服务端按 dm_type 判定是否表情包弹幕; 缺字段(=0)会把 unique
     * 当纯文本, 回推 room_xxx/official_xxx 明文。
     */
    fun send(roomId: Long, msg: String, color: Long = 0xFFFFFFL, dmType: Int = 0): SendResult {
        if (!BiliAccount.loggedIn) { DiagLog.i("弹幕发送未登录 room=$roomId"); return SendResult.NotLoggedIn }
        val csrf = BiliAccount.csrf() ?: run { DiagLog.i("弹幕发送缺 csrf room=$roomId"); return SendResult.NotLoggedIn }
        val trimmed = msg.trim()
        if (trimmed.isEmpty()) return SendResult.Failure(-1, "空内容")
        DiagLog.i("弹幕发送 room=$roomId dmType=$dmType len=${trimmed.length} msg=[$trimmed]")
        return runCatching {
            val form = mapOf(
                "roomid" to roomId.toString(),
                "msg" to trimmed,
                "rnd" to System.currentTimeMillis().toString(),
                "color" to color.toString(),
                "mode" to "1",
                "fontsize" to "25",
                "dm_type" to dmType.toString(),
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

    /** 表情列表按房间号缓存: 同房间重开弹窗不再重复拉接口; system/official 全站固定, room 表情随房隔离不串。 */
    private val emoticonCache = mutableMapOf<Long, List<Emote>>()

    /**
     * 拉取当前直播间可用表情列表(官方 + 房间表情), 扁平化供面板选择。
     * 未登录/风控失败返回空列表, 面板退化为纯文字输入。IO 调用, 勿在主线程跑。
     */
    fun emoticons(roomId: Long): List<Emote> =
        emoticonCache[roomId] ?: fetchEmoticons(roomId).also { if (it.isNotEmpty()) emoticonCache[roomId] = it }

    private fun fetchEmoticons(roomId: Long): List<Emote> = runCatching {
        val api = "https://api.live.bilibili.com/xlive/web-ucenter/v2/emoticon/GetEmoticons?platform=pc&room_id=$roomId"
        val c = getConnection(api, referer = "https://live.bilibili.com/$roomId")
        c.connectTimeout = 8_000; c.readTimeout = 8_000
        val body = c.inputStream.bufferedReader().readText(); c.disconnect()
        val root = JSONObject(body)
        if (root.optInt("code", -1) != 0) {
            DiagLog.i("表情列表失败 room=$roomId code=${root.optInt("code")} msg=${root.optString("message")}")
            return@runCatching emptyList()
        }
        val data = root.optJSONObject("data") ?: return@runCatching emptyList()
        val packs = data.optJSONArray("data") ?: return@runCatching emptyList()
        val out = mutableListOf<Emote>()
        for (i in 0 until packs.length()) {
            val pack = packs.optJSONObject(i) ?: continue
            val pkgName = pack.optString("pkg_name", "")
            val arr = pack.optJSONArray("emoticons") ?: continue
            for (j in 0 until arr.length()) {
                val e = arr.optJSONObject(j) ?: continue
                val rawUrl = e.optString("url", "")
                if (rawUrl.isBlank()) continue
                val unique = e.optString("emoticon_unique", "").ifBlank { e.optString("emotion_unique", "") }
                val emoUnique = e.optString("emotion_unique", "")
                val emojiField = e.optString("emoji", "")
                val descript = e.optString("descript", "")
                val label = emojiField.ifBlank { unique }
                DiagLog.i("表情raw: unique=[$unique] emotion_unique=[$emoUnique] emoji=[$emojiField] descript=[$descript]")
                out += Emote(
                    url = httpsUrl(rawUrl),
                    width = e.optInt("width", 0),
                    height = e.optInt("height", 0),
                    unique = unique,
                    label = label,
                    category = emoticonCategory(unique),
                    pkgName = pkgName,
                )
            }
        }
        DiagLog.i("表情列表成功 room=$roomId 数量=${out.size}")
        out
    }.getOrElse {
        DiagLog.i("表情列表异常 room=$roomId: ${it.message ?: it::class.java.simpleName}")
        emptyList()
    }

    /** 按 emoticon_unique 前缀归类: emoji_=系统小黄脸可混排; room_=房间专属; 其余=通用大表情, 两类大表情均直发。 */
    private fun emoticonCategory(unique: String): String = when {
        unique.startsWith("emoji_") -> "system"
        unique.startsWith("room_") -> "room"
        else -> "official"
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
