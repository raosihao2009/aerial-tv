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
    private const val CACHE_MS = 7 * 24 * 3600 * 1000L
    private const val PREFS = "live_sources"
    private const val KEY_MODES = "icon_modes"
    private const val KEY_NAMES = "anchor_names"

    const val MODE_AVATAR = "avatar"
    const val MODE_OWN = "own"
    const val MODE_BUILTIN = "builtin"
    private val MODES = setOf(MODE_AVATAR, MODE_OWN, MODE_BUILTIN)

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 已缓存的头像文件, 不存在返回 null。 */
    fun file(context: Context, id: String): File? =
        File(context.filesDir, "live_avatar_$id.jpg").takeIf { it.exists() }

    /** 直播地址变更后清掉旧主播头像缓存, 避免新房主头像拉取前卡片还挂着上一路的头像。 */
    fun invalidateAvatar(context: Context, id: String) {
        runCatching { File(context.filesDir, "live_avatar_$id.jpg").takeIf { it.exists() }?.delete() }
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
     * 拉取并缓存头像。文件未过期直接跳过; 调用方需在 IO 线程执行。
     * @param roomId B 站直播间实际房间号(短链已跟随解析后的)
     */
    fun ensureCached(context: Context, id: String, roomId: Long) {
        val existing = file(context, id)
        if (existing != null && System.currentTimeMillis() - existing.lastModified() < CACHE_MS) return
        val faceRaw = BiliLiveApi.anchorFace(roomId)
        if (faceRaw.isNullOrBlank()) {
            app.orchard.tv.system.DiagLog.i("头像: 未取到主播头像 id=$id room=$roomId")
            return
        }
        // 个别头像地址是协议相对写法(//i0.hdslb.com/...), 补 https 头再下载。
        val face = if (faceRaw.startsWith("//")) "https:$faceRaw" else faceRaw
        runCatching {
            val conn = URL(face).openConnection() as HttpURLConnection
            conn.connectTimeout = 8_000; conn.readTimeout = 8_000
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36")
            val raw = conn.inputStream.use { it.readBytes() }
            conn.disconnect()
            val bmp = BitmapFactory.decodeByteArray(raw, 0, raw.size) ?: run {
                app.orchard.tv.system.DiagLog.i("头像: 下载内容解码失败 id=$id 字节=${raw.size}")
                return@runCatching
            }
            val scaled = if (bmp.width > 480) {
                Bitmap.createScaledBitmap(bmp, 480, (480 * bmp.height / bmp.width), true)
            } else bmp
            val out = File(context.filesDir, "live_avatar_$id.jpg")
            FileOutputStream(out).use { scaled.compress(Bitmap.CompressFormat.JPEG, 85, it) }
            if (scaled != bmp) scaled.recycle()
            invalidateBlur(context, id)
            app.orchard.tv.system.DiagLog.i("头像: 已缓存 id=$id room=$roomId 字节=${out.length()}")
        }.onFailure {
            app.orchard.tv.system.DiagLog.i("头像: 下载写盘失败 id=$id: ${it.message ?: it::class.java.simpleName}")
        }
    }
}
