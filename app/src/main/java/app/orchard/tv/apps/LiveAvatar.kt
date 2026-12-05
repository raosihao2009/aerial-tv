package app.orchard.tv.apps

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 直播源主播头像缓存: B 站流拉到主播头像后压缩存本地 `live_avatar_<id>.jpg`,
 * 与用户上传图、内置图标一起作为卡片图标来源。非 B 站流不拉取; 拉取失败/无头像时回退现有图标。
 *
 * 每路源的图标来源模式存在 `live_sources` 的 `icon_modes` 里:
 *  - [MODE_AVATAR](缺省): 用户上传 > 主播头像 > 内置图(自动混合)
 *  - [MODE_OWN]:        只用用户上传图, 忽略头像, 无上传则回退内置
 *  - [MODE_BUILTIN]:    只用内置图, 忽略上传与头像
 */
object LiveAvatar {
    private const val CACHE_MS = 7 * 24 * 3600 * 1000L
    private const val PREFS = "live_sources"
    private const val KEY_MODES = "icon_modes"

    const val MODE_AVATAR = "avatar"
    const val MODE_OWN = "own"
    const val MODE_BUILTIN = "builtin"
    private val MODES = setOf(MODE_AVATAR, MODE_OWN, MODE_BUILTIN)

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 已缓存的头像文件, 不存在返回 null。 */
    fun file(context: Context, id: String): File? =
        File(context.filesDir, "live_avatar_$id.jpg").takeIf { it.exists() }

    /** 用户上传图文件, 不存在返回 null。 */
    fun uploadFile(context: Context, id: String): File? =
        File(context.filesDir, "live_icon_$id.jpg").takeIf { it.exists() }

    fun hasUpload(context: Context, id: String): Boolean = uploadFile(context, id) != null

    fun hasAvatar(context: Context, id: String): Boolean = file(context, id) != null

    /** 这一路源当前的图标来源模式, 缺省为头像自动混合。 */
    fun iconMode(context: Context, id: String): String {
        val o = JSONObject(prefs(context).getString(KEY_MODES, "{}") ?: "{}")
        val raw = o.optString(id, MODE_AVATAR)
        return if (raw in MODES) raw else MODE_AVATAR
    }

    /** 记录这一路源选择的图标来源模式。 */
    fun setIconMode(context: Context, id: String, mode: String) {
        val safe = if (mode in MODES) mode else MODE_AVATAR
        val prefs = prefs(context)
        val o = JSONObject(prefs.getString(KEY_MODES, "{}") ?: "{}")
        o.put(id, safe)
        prefs.edit().putString(KEY_MODES, o.toString()).apply()
    }

    /**
     * 按模式解析最终应展示的图片文件; 返回 null 表示走内置 drawable。
     * 供 HTTP 图标端点与各处 Compose 图标读取统一使用。
     */
    fun resolve(context: Context, id: String): File? {
        val upload = uploadFile(context, id)
        val avatar = file(context, id)
        return when (iconMode(context, id)) {
            MODE_BUILTIN -> null
            MODE_OWN -> upload
            else -> upload ?: avatar
        }
    }

    /**
     * 拉取并缓存头像。文件未过期直接跳过; 调用方需在 IO 线程执行。
     * @param roomId B 站直播间实际房间号(短链已跟随解析后的)
     */
    fun ensureCached(context: Context, id: String, roomId: Long) {
        val existing = file(context, id)
        if (existing != null && System.currentTimeMillis() - existing.lastModified() < CACHE_MS) return
        val face = BiliLiveApi.anchorFace(roomId) ?: return
        runCatching {
            val conn = URL(face).openConnection() as HttpURLConnection
            conn.connectTimeout = 8_000; conn.readTimeout = 8_000
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36")
            val raw = conn.inputStream.use { it.readBytes() }
            conn.disconnect()
            val bmp = BitmapFactory.decodeByteArray(raw, 0, raw.size) ?: return
            val scaled = if (bmp.width > 480) {
                Bitmap.createScaledBitmap(bmp, 480, (480 * bmp.height / bmp.width), true)
            } else bmp
            val out = File(context.filesDir, "live_avatar_$id.jpg")
            FileOutputStream(out).use { scaled.compress(Bitmap.CompressFormat.JPEG, 85, it) }
            if (scaled != bmp) scaled.recycle()
        }
    }
}
