package app.orchard.tv.apps

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * B 站直播接口公共层: 匿名 buvid3、登录 Cookie、play info 请求与解析。
 * 取流(预览组件)和开播/档位状态轮询(ViewModel)共用, 避免两套请求头、两套解析。
 */
object BiliLiveApi {
    private var buvid3: String? = null

    /** 统一 UA: 与直播流数据请求一致的安卓 Chrome Mobile, 对齐 BT 带登录态时的 UA。 */
    private const val UA =
        "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
    private const val REFERER = "https://live.bilibili.com/"
    private const val ORIGIN = "https://www.bilibili.com"

    /** 匿名 buvid3: 进程内缓存, 拿不到给占位串(访客档仍能请求)。 */
    fun buvid3(): String = buvid3 ?: runCatching {
        val c = URL("https://api.bilibili.com/x/frontend/finger/spi").openConnection() as HttpURLConnection
        c.setRequestProperty("User-Agent", UA)
        c.connectTimeout = 8000; c.readTimeout = 8000
        val body = c.inputStream.bufferedReader().readText(); c.disconnect()
        val b3 = JSONObject(body).getJSONObject("data").getString("b_3")
        buvid3 = b3; b3
    }.getOrDefault("buvid3_placeholder")

    /** 直播请求 Cookie: 匿名 buvid3 在前, 已登录再追加 B 站登录态。 */
    fun cookieHeader(): String =
        listOfNotNull("buvid3=${buvid3()}", BiliAccount.cookie).joinToString("; ")

    /**
     * 用本地 cookie 复核服务端是否仍认登录态。
     * @return login=已登录; anon=服务端未登录(-101/未登录); fail=网络或解析失败(不据此清登录态)。
     * 与取流用同一份 [cookieHeader], 用来二分: 取流被压匿名时, 是 cookie 失效还是取流接口被风控。
     */
    fun navLoginState(): String = runCatching {
        val c = URL("https://api.bilibili.com/x/web-interface/nav").openConnection() as HttpURLConnection
        c.setRequestProperty("User-Agent", UA)
        c.setRequestProperty("Referer", REFERER)
        c.setRequestProperty("Origin", ORIGIN)
        c.setRequestProperty("Cookie", cookieHeader())
        c.connectTimeout = 8_000; c.readTimeout = 8_000
        val root = JSONObject(c.inputStream.bufferedReader().readText()); c.disconnect()
        val code = root.optInt("code", -1)
        val isLogin = root.optJSONObject("data")?.optBoolean("is_login", false) ?: false
        when {
            code == 0 && isLogin -> "login"
            code == -101 || !isLogin -> "anon"
            else -> "fail"
        }
    }.getOrElse { "fail" }

    /** 请求 play info, 返回响应的 data 节点; 失败为 null。qn=0 表示不指定档。 */
    fun playInfo(roomId: Long, qn: Int = 0): JSONObject? = runCatching {
        val api = "https://api.live.bilibili.com/xlive/web-room/v2/index/getRoomPlayInfo?room_id=$roomId" +
            "&protocol=0,1&format=0,1,2&codec=0,1&qn=$qn&platform=web&ptype=8&dolby=5&panorama=1"
        val c = URL(api).openConnection() as HttpURLConnection
        c.setRequestProperty("User-Agent", UA)
        c.setRequestProperty("Referer", REFERER)
        c.setRequestProperty("Origin", ORIGIN)
        c.setRequestProperty("Cookie", cookieHeader())
        c.connectTimeout = 10_000; c.readTimeout = 10_000
        val body = c.inputStream.bufferedReader().readText(); c.disconnect()
        JSONObject(body).optJSONObject("data")
    }.getOrNull()

    /** live_status: 1 开播, 其它为下播/未知。 */
    fun liveStatus(data: JSONObject?): Int = data?.optInt("live_status", 1) ?: 1

    /**
     * playurl 里是否还有可用流轨: 任一 codec 带非空 url_info 即算有流。
     * 下播/无流房 live_status 可能滞后仍回 1, 但 stream/codec/url_info 全空 —— 空轨比状态位更硬。
     */
    fun hasStream(data: JSONObject?): Boolean {
        val streams = data?.optJSONObject("playurl_info")?.optJSONObject("playurl")?.optJSONArray("stream")
            ?: return false
        for (i in 0 until streams.length()) {
            val fmts = streams.getJSONObject(i).optJSONArray("format") ?: continue
            for (j in 0 until fmts.length()) {
                val codecs = fmts.getJSONObject(j).optJSONArray("codec") ?: continue
                for (k in 0 until codecs.length()) {
                    val ui = codecs.getJSONObject(k).optJSONArray("url_info")
                    if (ui != null && ui.length() > 0) return true
                }
            }
        }
        return false
    }

    /**
     * 直播间主播头像 URL: 优先 getInfoByRoom 的 data.anchor_info.base_info.face;
     * 该节点被风控/缺字段时回退 get_anchor_in_room 的 data.info.face。两路都拿不到返回 null。
     */
    fun anchorFace(roomId: Long): String? =
        infoNode(roomId)?.optString("face")?.takeIf { it.isNotBlank() }

    /** 主播 B 站昵称(uname): 与头像同两路节点; 拿不到回退 getRoomInfoOld 的房间标题兜底(匿名侧昵称接口受限)。 */
    fun anchorName(roomId: Long): String? =
        infoNode(roomId)?.optString("uname")?.takeIf { it.isNotBlank() }
            ?: runCatching { anchorUid(roomId)?.let { titleByOld(it) } }.getOrNull()

    /** getRoomInfoOld(按 mid)返回的房间标题; 匿名可用, 仅作昵称兜底。 */
    private fun titleByOld(uid: Long): String? = runCatching {
        val api = "https://api.live.bilibili.com/room/v1/Room/getRoomInfoOld?mid=$uid"
        val body = getBody(api) ?: return@runCatching null
        JSONObject(body).optJSONObject("data")?.optString("title")
            ?.takeIf { it.isNotBlank() }
    }.getOrNull()

    /** 主播 UID: get_anchor_in_room 的 info.uid(匿名可用); 取不到返回 null。 */
    private fun anchorUid(roomId: Long): Long? = runCatching {
        val api = "https://api.live.bilibili.com/live_user/v1/UserInfo/get_anchor_in_room?roomid=$roomId"
        val body = getBody(api) ?: return@runCatching null
        JSONObject(body).optJSONObject("data")?.optJSONObject("info")
            ?.optLong("uid").takeIf { it != 0L }
    }.getOrNull()

    /** getRoomInfoOld(按 mid)返回的 data.cover: 匿名可用, 即主播后台设置的横版封面。 */
    private fun coverByOld(uid: Long): String? = runCatching {
        val api = "https://api.live.bilibili.com/room/v1/Room/getRoomInfoOld?mid=$uid"
        val body = getBody(api) ?: return@runCatching null
        JSONObject(body).optJSONObject("data")?.optString("cover")
            ?.takeIf { it.isNotBlank() }
    }.getOrNull()

    /**
     * 房间封面 URL: 优先走匿名可用的 getRoomInfoOld(先 anchor_in_room 换 uid);
     * 再备 getInfoByRoom 的 room_info.cover(兼容 cover_url)。缺字段/风控返回 null。
     */
    fun roomCover(roomId: Long): String? {
        // 一路: 匿名可用的 getRoomInfoOld(先 anchor_in_room 换 uid)。
        val uid = anchorUid(roomId)
        if (uid != null) {
            coverByOld(uid)?.let { return it }
            app.orchard.tv.system.DiagLog.i("封面: getRoomInfoOld 无封面 room=$roomId uid=$uid")
        } else {
            app.orchard.tv.system.DiagLog.i("封面: anchor_in_room 未取到 uid room=$roomId")
        }
        // 备用: getInfoByRoom 的 room_info.cover(兼容 cover_url)。
        return roomInfoNode(roomId)?.let { ri ->
            ri.optString("cover").takeIf { it.isNotBlank() }
                ?: ri.optString("cover_url").takeIf { it.isNotBlank() }
        }
    }

    /** getInfoByRoom 的 data.room_info 节点; 风控/缺房返回 null。 */
    private fun roomInfoNode(roomId: Long): JSONObject? = runCatching {
        val api = "https://api.live.bilibili.com/xlive/web-room/v1/index/getInfoByRoom?room_id=$roomId"
        val body = getBody(api) ?: return@runCatching null
        JSONObject(body).optJSONObject("data")?.optJSONObject("room_info")
    }.getOrNull()

    /** 两路接口里主播基础信息节点(base_info / info)合并, 头像与昵称都从这里取。 */
    private fun infoNode(roomId: Long): JSONObject? =
        fromInfoByRoom(roomId) ?: fromAnchorInRoom(roomId)

    private fun fromInfoByRoom(roomId: Long): JSONObject? = runCatching {
        val api = "https://api.live.bilibili.com/xlive/web-room/v1/index/getInfoByRoom?room_id=$roomId"
        val body = getBody(api) ?: return@runCatching null
        JSONObject(body).optJSONObject("data")
            ?.optJSONObject("anchor_info")?.optJSONObject("base_info")
    }.getOrNull()

    private fun fromAnchorInRoom(roomId: Long): JSONObject? = runCatching {
        val api = "https://api.live.bilibili.com/live_user/v1/UserInfo/get_anchor_in_room?roomid=$roomId"
        val body = getBody(api) ?: return@runCatching null
        JSONObject(body).optJSONObject("data")?.optJSONObject("info")
    }.getOrNull()

    private fun getBody(api: String): String? = runCatching {
        val c = URL(api).openConnection() as HttpURLConnection
        c.setRequestProperty("User-Agent", UA)
        c.setRequestProperty("Referer", REFERER)
        c.setRequestProperty("Origin", ORIGIN)
        c.setRequestProperty("Cookie", cookieHeader())
        c.connectTimeout = 8_000; c.readTimeout = 8_000
        val body = c.inputStream.bufferedReader().readText(); c.disconnect(); body
    }.getOrNull()

    /** 收集响应里所有 codec 的 accept_qn, 降序去重; 拿不到返回空列表(调用方自行兜底)。 */
    fun acceptedQn(data: JSONObject?): List<Int> {
        val set = mutableSetOf<Int>()
        val streams = data?.optJSONObject("playurl_info")?.optJSONObject("playurl")?.optJSONArray("stream")
            ?: return emptyList()
        for (i in 0 until streams.length()) {
            val fmts = streams.optJSONObject(i)?.optJSONArray("format") ?: continue
            for (j in 0 until fmts.length()) {
                val codecs = fmts.optJSONObject(j)?.optJSONArray("codec") ?: continue
                for (k in 0 until codecs.length()) {
                    codecs.optJSONObject(k)?.optJSONArray("accept_qn")?.let { arr ->
                        for (a in 0 until arr.length()) set.add(arr.optInt(a))
                    }
                }
            }
        }
        return set.sortedDescending()
    }
}
