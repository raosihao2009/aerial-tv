package app.orchard.tv.apps

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import app.orchard.tv.wallpaper.Images
import app.orchard.tv.wallpaper.Wallpapers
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
 * 显式选择的模式互斥; 从未设置过的源走「上传 > 头像 > 内置」缺省混合兜底:
 *  - [MODE_AVATAR]:   只出主播头像(显式选择时); 无记录缺省时上传 > 头像
 *  - [MODE_OWN]:      只出用户上传图, 无上传则回退内置
 *  - [MODE_BUILTIN]:  只用内置图, 忽略上传与头像
 */
object LiveAvatar {
    /** 头像兜底 TTL: 主播很少换头像, 一周强制重拉一次。 */
    private const val FACE_TTL = 7 * 24 * 3600 * 1000L
    /** 封面兜底 TTL: 封面换得勤, 一天强制重拉一次。 */
    private const val COVER_TTL = 24 * 3600 * 1000L
    /** 信息接口比对节流: 距上次比对不足这么久, 本地有图就不敲接口(进预览的 force 调用除外)。 */
    private const val CHECK_INTERVAL = 10 * 60 * 1000L
    private const val PREFS = "live_sources"
    private const val KEY_MODES = "icon_modes"
    private const val KEY_NAMES = "anchor_names"
    private const val KEY_FACE_URLS = "face_urls"
    private const val KEY_COVER_URLS = "cover_urls"
    private const val KEY_CHECK_AT = "img_check_at"

    const val MODE_AVATAR = "avatar"
    const val MODE_OWN = "own"
    const val MODE_BUILTIN = "builtin"
    private val MODES = setOf(MODE_AVATAR, MODE_OWN, MODE_BUILTIN)

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 读取某路在某张指纹表里记录的上次下载 URL; 无记录返回 null。 */
    private fun recordedUrl(context: Context, key: String, id: String): String? =
        JSONObject(prefs(context).getString(key, "{}") ?: "{}")
            .optString(id).takeIf { it.isNotBlank() }

    /** 记下某路本次下载用的 URL 指纹。 */
    private fun saveUrl(context: Context, key: String, id: String, url: String) {
        val p = prefs(context)
        val o = JSONObject(p.getString(key, "{}") ?: "{}")
        o.put(id, url)
        p.edit().putString(key, o.toString()).apply()
    }

    /** 清掉某路在某张指纹表里的记录(换地址/删源时连同旧图一起清)。 */
    private fun clearUrl(context: Context, key: String, id: String) {
        val p = prefs(context)
        val o = JSONObject(p.getString(key, "{}") ?: "{}")
        o.remove(id)
        p.edit().putString(key, o.toString()).apply()
    }

    private fun lastCheck(context: Context, id: String): Long =
        JSONObject(prefs(context).getString(KEY_CHECK_AT, "{}") ?: "{}").optLong(id, 0L)

    private fun saveCheck(context: Context, id: String, now: Long) {
        val p = prefs(context)
        val o = JSONObject(p.getString(KEY_CHECK_AT, "{}") ?: "{}")
        o.put(id, now)
        p.edit().putString(KEY_CHECK_AT, o.toString()).apply()
    }

    /** 已缓存的头像文件, 不存在返回 null。 */
    fun file(context: Context, id: String): File? =
        File(context.filesDir, "live_avatar_$id.jpg").takeIf { it.exists() }

    /** 直播地址变更后清掉旧主播头像缓存, 避免新房主头像拉取前卡片还挂着上一路的头像。 */
    fun invalidateAvatar(context: Context, id: String) {
        runCatching { File(context.filesDir, "live_avatar_$id.jpg").takeIf { it.exists() }?.delete() }
        clearUrl(context, KEY_FACE_URLS, id)
        invalidateCover(context, id)
        invalidateBlur(context, id)
    }

    /** 用户上传图文件, 不存在返回 null。 */
    fun uploadFile(context: Context, id: String): File? =
        File(context.filesDir, "live_icon_$id.jpg").takeIf { it.exists() }

    /** 删掉某路源的上传图缓存(源删除时); 换地址不清——图是用户自己传的, 保留可切回。 */
    fun invalidateIcon(context: Context, id: String) {
        runCatching { File(context.filesDir, "live_icon_$id.jpg").takeIf { it.exists() }?.delete() }
    }

    /** 直播帧快照文件: 电视端出帧后落盘, 供手机端垫图取同一张(手机 H5 跨源抓不到流帧)。 */
    fun frameFile(context: Context, id: String): File = File(context.filesDir, "live_frame_$id.jpg")

    /** 把当前直播帧(已裁剪铺满)压缩落盘; 失败静默, 手机端退回头像海报兜底。 */
    fun saveFrame(context: Context, id: String, bmp: Bitmap) {
        runCatching {
            val scaled = if (bmp.width > 640) Bitmap.createScaledBitmap(bmp, 640, (640 * bmp.height / bmp.width), true) else bmp
            FileOutputStream(frameFile(context, id)).use { scaled.compress(Bitmap.CompressFormat.JPEG, 80, it) }
            if (scaled !== bmp) scaled.recycle()
        }
    }

    /** 清掉某路的帧快照(换地址/删除源时)。 */
    fun invalidateFrame(context: Context, id: String) {
        runCatching { frameFile(context, id).takeIf { it.exists() }?.delete() }
    }

    /** 房间封面文件: 主播后台设置的横版封面, 切源过渡幕优先取它。 */
    fun coverFile(context: Context, id: String): File = File(context.filesDir, "live_cover_$id.jpg")

    /** 清掉某路的封面缓存(换地址/删除源/封面更新后重拉)。 */
    fun invalidateCover(context: Context, id: String) {
        runCatching { coverFile(context, id).takeIf { it.exists() }?.delete() }
        clearUrl(context, KEY_COVER_URLS, id)
    }

    /** 预生成模糊垫图文件: 基于卡片图标裁剪铺满 + 软模糊落盘, 不依赖直播流帧。 */
    fun blurFile(context: Context, id: String): File = File(context.filesDir, "live_blur_$id.jpg")

    /** 清掉某路的预生成垫图(图标/头像/上传图更新后重生成)。 */
    fun invalidateBlur(context: Context, id: String) {
        runCatching { blurFile(context, id).takeIf { it.exists() }?.delete() }
    }

    /**
     * 确保该路预生成模糊垫图存在: 取当前卡片图标(上传 > 头像 > 内置)裁铺屏幕比例后软模糊落盘;
     * 旧垫图已存在且新于图标则跳过。无图标退中性灰底板。需在 IO 线程调用。
     */
    fun ensureBlur(context: Context, id: String) {
        val out = blurFile(context, id)
        val src = resolve(context, id)?.takeIf { it.exists() }
        if (out.exists() && out.lastModified() >= (src?.lastModified() ?: 0L)) return
        val icon = src?.let { BitmapFactory.decodeFile(it.path) } ?: builtInIcon(context, id)
        val base = icon ?: neutralBitmap()
        val w = Wallpapers.screenW.coerceAtLeast(1)
        val h = Wallpapers.screenH.coerceAtLeast(1)
        val covered = Images.cover(base, w, h)
        val frosted = Images.frost(covered)
        FileOutputStream(out).use { frosted.compress(Bitmap.CompressFormat.JPEG, 80, it) }
        if (covered !== base) covered.recycle()
        frosted.recycle()
        if (icon == null) base.recycle()
    }

    /** 内置六路直播图标解码; 无匹配返回 null。与 Apps.kt builtInLiveIcon 一致。 */
    private fun builtInIcon(context: Context, id: String): Bitmap? = when (id) {
        "preset_0" -> app.orchard.tv.R.drawable.live_cctv
        "preset_1" -> app.orchard.tv.R.drawable.live_yangshipin
        "preset_2" -> app.orchard.tv.R.drawable.live_cctvkuikan
        "preset_3" -> app.orchard.tv.R.drawable.live_kuikan
        "preset_4" -> app.orchard.tv.R.drawable.live_dongfangmingzhu
        "preset_5" -> app.orchard.tv.R.drawable.live_dengzi
        else -> null
    }?.let { BitmapFactory.decodeResource(context.resources, it) }

    private fun neutralBitmap(): Bitmap {
        val b = Bitmap.createBitmap(16, 9, Bitmap.Config.ARGB_8888)
        Canvas(b).drawColor(Color.rgb(38, 40, 46))
        return b
    }

    fun hasUpload(context: Context, id: String): Boolean = uploadFile(context, id) != null

    fun hasAvatar(context: Context, id: String): Boolean = file(context, id) != null

    /** 清晰图标位图(不模糊、不裁铺): 用于切源间隙垫底; 取 resolve 文件原图或内置图标, 无则 null。 */
    fun clearBitmap(context: Context, id: String): Bitmap? {
        val file = resolve(context, id)
        return file?.let { runCatching { BitmapFactory.decodeFile(it.path) }.getOrNull() }
            ?: builtInIcon(context, id)
    }

    /** 已缓存的主播昵称(B 站 uname), 没拉到返回 null。 */
    fun cachedName(context: Context, id: String): String? =
        JSONObject(prefs(context).getString(KEY_NAMES, "{}") ?: "{}")
            .optString(id).takeIf { it.isNotBlank() }

    /** 缓存本次解析到的主播昵称; 空串不覆盖已有记录。 */
    fun cacheName(context: Context, id: String, name: String?) {
        val safe = name?.takeIf { it.isNotBlank() } ?: return
        val p = prefs(context)
        val o = JSONObject(p.getString(KEY_NAMES, "{}") ?: "{}")
        o.put(id, safe)
        p.edit().putString(KEY_NAMES, o.toString()).apply()
    }

    /** 这一路源当前的图标来源模式, 缺省为头像自动混合。 */
    fun iconMode(context: Context, id: String): String {
        val o = JSONObject(prefs(context).getString(KEY_MODES, "{}") ?: "{}")
        val raw = o.optString(id, MODE_AVATAR)
        return if (raw in MODES) raw else MODE_AVATAR
    }

    /** 这一路源是否在偏好里留有显式模式记录; 无记录时走缺省混合兜底。 */
    private fun hasModeRecord(context: Context, id: String): Boolean {
        val o = JSONObject(prefs(context).getString(KEY_MODES, "{}") ?: "{}")
        return o.has(id)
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
     * 显式选择的模式互斥: 头像只出头像、我的图片只出上传图、自带不出图;
     * 从未设置过的源才走「上传 > 头像」的缺省混合兜底。
     */
    fun resolve(context: Context, id: String): File? {
        val upload = uploadFile(context, id)
        val avatar = file(context, id)
        return when (iconMode(context, id)) {
            MODE_BUILTIN -> null
            MODE_OWN -> upload
            MODE_AVATAR -> if (hasModeRecord(context, id)) avatar else upload ?: avatar
            else -> upload ?: avatar
        }
    }

    /**
     * 通用图片缓存刷新: URL 指纹比对 + 比对节流 + 兜底 TTL。
     * - 非 force 且本地有图、距上次比对不足 [CHECK_INTERVAL]: 不敲信息接口, 沿用缓存。
     * - 接口没给到 URL: 沿用现有旧图(不删), 也不刷新检查时间, 下轮再试。
     * - 本地无图 / URL 指纹变了 / 超兜底 TTL: 重新下载落盘并更新指纹。
     * @param latestUrl 信息接口取最新图 URL, 入参为 roomId。
     */
    private fun ensureImage(
        context: Context,
        id: String,
        roomId: Long,
        out: File,
        urlKey: String,
        ttl: Long,
        maxWidth: Int,
        tag: String,
        force: Boolean,
        latestUrl: (Long) -> String?,
    ) {
        val now = System.currentTimeMillis()
        if (!force && out.exists() && now - lastCheck(context, id) < CHECK_INTERVAL) return
        val latest = latestUrl(roomId)
        if (latest.isNullOrBlank()) {
            app.orchard.tv.system.DiagLog.i("$tag: 未取到$tag id=$id room=$roomId")
            return
        }
        saveCheck(context, id, now)
        val recorded = recordedUrl(context, urlKey, id)
        val urlChanged = recorded != latest
        val ttlExpired = !out.exists() || now - out.lastModified() > ttl
        if (out.exists() && !urlChanged && !ttlExpired) return

        val safe = httpsUrl(latest)
        val ok = downloadImage(safe, out, maxWidth, tag, id)
        if (ok) {
            saveUrl(context, urlKey, id, latest)
            if (tag == "头像") invalidateBlur(context, id)
            app.orchard.tv.system.DiagLog.i("$tag: 已缓存 id=$id room=$roomId 字节=${out.length()}")
        }
    }

    /** 协议相对 `//` 与明文 `http://` 一律升 https: B 站图床支持 https, 且未在明文白名单, http 直连会被系统拦成白槽。 */
    private fun httpsUrl(url: String): String = when {
        url.startsWith("//") -> "https:$url"
        url.startsWith("http://") -> "https://" + url.removePrefix("http://")
        else -> url
    }

    /** 下载图片并按 maxWidth 等比缩放落盘; 成功返回 true。 */
    private fun downloadImage(url: String, out: File, maxWidth: Int, tag: String, id: String): Boolean = runCatching {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 8_000; conn.readTimeout = 8_000
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36")
        val bytes = conn.inputStream.use { it.readBytes() }
        conn.disconnect()
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: run {
            app.orchard.tv.system.DiagLog.i("$tag: 下载内容解码失败 id=$id 字节=${bytes.size}")
            return false
        }
        val scaled = if (maxWidth > 0 && bmp.width > maxWidth) {
            Bitmap.createScaledBitmap(bmp, maxWidth, (maxWidth * bmp.height / bmp.width), true)
        } else bmp
        FileOutputStream(out).use { scaled.compress(Bitmap.CompressFormat.JPEG, 85, it) }
        if (scaled !== bmp) scaled.recycle()
        true
    }.onFailure {
        app.orchard.tv.system.DiagLog.i("$tag: 下载写盘失败 id=$id: ${it.message ?: it::class.java.simpleName}")
    }.getOrDefault(false)

    /**
     * 拉取并缓存主播头像。URL 指纹比对 + 10 分钟节流 + 7 天兜底 TTL; 调用方需在 IO 线程。
     * @param force 绕过节流(进预览/改地址后即时刷新用)。
     */
    fun ensureCached(context: Context, id: String, roomId: Long, force: Boolean = false) =
        ensureImage(
            context, id, roomId,
            File(context.filesDir, "live_avatar_$id.jpg"),
            KEY_FACE_URLS, FACE_TTL, 480, "头像", force,
        ) { BiliLiveApi.anchorFace(it) }

    /**
     * 拉取并缓存房间封面。URL 指纹比对 + 10 分钟节流 + 1 天兜底 TTL; 调用方需在 IO 线程。
     * @param force 绕过节流(进预览即时刷新用)。
     */
    fun ensureCoverCached(context: Context, id: String, roomId: Long, force: Boolean = false) =
        ensureImage(
            context, id, roomId,
            coverFile(context, id),
            KEY_COVER_URLS, COVER_TTL, Wallpapers.screenW.coerceAtLeast(640), "封面", force,
        ) { BiliLiveApi.roomCover(it) }

    /** 按直链 URL 落盘头像(关注房: 列表响应已带 face 直链, 不再绕房间信息接口往返)。IO 线程调用。 */
    fun ensureAvatarByUrl(context: Context, id: String, url: String?) {
        if (url.isNullOrBlank()) return
        ensureImageByUrl(context, File(context.filesDir, "live_avatar_$id.jpg"), KEY_FACE_URLS,
            FACE_TTL, 480, "头像", id, url)
    }

    /** 按直链 URL 落盘封面(关注房 cover_from_user)。IO 线程调用。 */
    fun ensureCoverByUrl(context: Context, id: String, url: String?) {
        if (url.isNullOrBlank()) return
        ensureImageByUrl(context, coverFile(context, id), KEY_COVER_URLS,
            COVER_TTL, Wallpapers.screenW.coerceAtLeast(640), "封面", id, url)
    }

    /** 直链版本的图片缓存: URL 指纹比对 + TTL, 不再调信息接口换地址。 */
    private fun ensureImageByUrl(
        context: Context,
        out: File,
        urlKey: String,
        ttl: Long,
        maxWidth: Int,
        tag: String,
        id: String,
        url: String,
    ) {
        val now = System.currentTimeMillis()
        val recorded = recordedUrl(context, urlKey, id)
        val ttlExpired = !out.exists() || now - out.lastModified() > ttl
        if (out.exists() && recorded == url && !ttlExpired) return
        val safe = httpsUrl(url)
        val ok = downloadImage(safe, out, maxWidth, tag, id)
        if (ok) {
            saveUrl(context, urlKey, id, url)
            if (tag == "头像") invalidateBlur(context, id)
        }
    }
}
