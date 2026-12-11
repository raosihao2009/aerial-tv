package app.orchard.tv.apps

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import app.orchard.tv.system.DiagLog

/**
 * B 站登录态(web 扫码)。凭据只存在本应用私有 prefs, 不写进诊断日志、不上报。
 * 直播取流的 Cookie 头把这里的登录态追加在匿名 buvid3 后面; 未登录时为 null, 走访客档。
 */
object BiliAccount {
    private const val PREFS = "bili_account"
    private const val KEY_COOKIE = "cookie"
    private const val KEY_UID = "uid"

    private lateinit var prefs: SharedPreferences

    /** 整条登录 Cookie 串(`k=v; k2=v2`), 未登录为 null。 */
    var cookie by mutableStateOf<String?>(null); private set
    var uid by mutableStateOf<String?>(null); private set

    val loggedIn: Boolean get() = !cookie.isNullOrEmpty()

    /** 从登录 cookie 串解析 csrf(bili_jct), 发弹幕/写操作要带; 未登录或缺失为 null。 */
    fun csrf(): String? = cookie
        ?.split(";")?.map { it.trim() }
        ?.firstOrNull { it.startsWith("bili_jct=") }
        ?.substringAfter("=")?.trim()?.takeIf { it.isNotEmpty() }

    fun init(context: Context) {
        prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        cookie = prefs.getString(KEY_COOKIE, null)
        uid = prefs.getString(KEY_UID, null)
    }

    /**
     * 保存换取到的登录 cookie; 没有 SESSDATA 视为没登上, 不写。
     * 值内逗号/星号按 BT 同款规则编码: 已含 `%` 视为已是编码态原样保留;
     * 否则把 `,`→`%2C`、`*`→`%2A`, 避免逗号被 Cookie 头当分隔符截断。
     */
    fun save(cookies: Map<String, String>) {
        val sess = cookies["SESSDATA"]
        if (sess.isNullOrEmpty()) return
        val encoded = cookies.mapValues { (_, v) -> encodeCookieValue(v.trim().trim('"')) }
        val joined = encoded.entries.joinToString("; ") { (k, v) -> "$k=$v" }
        cookie = joined
        uid = encoded["DedeUserID"]?.trim() ?: uid
        // 只记键名/长度/是否含未编码分隔符, 不记 cookie 原值: 定位换票存坏用。
        val parts = cookies.entries.joinToString(",") { (k, v) ->
            val raw = v.trim().trim('"')
            val unencSep = if (',' in raw || '*' in raw) "sep!" else "sep-"
            "$k=${raw.length}/$unencSep"
        }
        DiagLog.i("登录保存: 键=[$parts] 总长=${joined.length}")
        prefs.edit {
            putString(KEY_COOKIE, joined)
            putString(KEY_UID, uid)
        }
    }

    /** 对齐 BT: 已含 `%` 原样; 否则编码逗号与星号, 防 Cookie 头截断。 */
    private fun encodeCookieValue(v: String): String =
        if ('%' in v) v else v.replace(",", "%2C").replace("*", "%2A")

    fun clear() {
        cookie = null
        uid = null
        prefs.edit { remove(KEY_COOKIE); remove(KEY_UID) }
    }
}
