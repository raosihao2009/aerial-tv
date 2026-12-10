package app.orchard.tv.system

import android.content.Context
import org.json.JSONArray
import java.io.File

/**
 * 私有目录兜底清理: 不替代各功能自己的删除路径, 只兜住"残留/无限增长"这一类。
 *
 * 开机在后台线程跑一次, 做两件事:
 *  1. photos/ 用户照片: 超数量或超总量时按最旧的删, 回到阈值内;
 *  2. live_icon_<id>.jpg 上传图: 对应源已不在 custom_list、也不是预设源的, 判为孤立残留删掉。
 *
 * 不碰: 选中/在用的图标、自定义图标库、精选图标、屏保视频、诊断日志(各自已有上限)。
 */
object StorageTrim {
    /** 照片保留张数上限; 超出先删最旧的。 */
    private const val MAX_PHOTOS = 120
    /** 照片目录总量上限; 超出按最旧的删。 */
    private const val MAX_PHOTOS_BYTES = 256L * 1024 * 1024
    /** 预设源 id 集合: 只是被隐藏时文件保留, 随时可恢复。 */
    private val PRESET_IDS = (0..5).map { "preset_$it" }.toSet()

    fun run(context: Context) {
        runCatching { trimPhotos(context) }
        runCatching { trimOrphanLiveIcons(context) }
    }

    private fun trimPhotos(context: Context) {
        val dir = File(context.filesDir, "photos")
        val files = dir.listFiles { f -> f.isFile && f.extension == "jpg" } ?: return
        if (files.isEmpty()) return
        // 最旧的在前, 删的时候从头删。
        val sorted = files.sortedBy { it.lastModified() }
        var total = files.sumOf { it.length() }
        var excess = sorted.size - MAX_PHOTOS
        for (f in sorted) {
            if (excess <= 0 && total <= MAX_PHOTOS_BYTES) break
            val len = f.length()
            if (f.delete()) total -= len
            excess--
        }
    }

    private fun trimOrphanLiveIcons(context: Context) {
        val prefs = context.getSharedPreferences("live_sources", Context.MODE_PRIVATE)
        val custom = runCatching {
            val arr = JSONArray(prefs.getString("custom_list", "[]") ?: "[]")
            (0 until arr.length()).map { arr.getJSONObject(it).getString("id") }.toSet()
        }.getOrNull() ?: return  // 解析不出存活源就不动这一类, 避免误删用户上传图
        val alive = custom + PRESET_IDS
        val dir = context.filesDir
        dir.listFiles { f ->
                f.isFile && f.name.startsWith("live_icon_") && f.name.endsWith(".jpg")
            }?.forEach { f ->
                val id = f.name.removePrefix("live_icon_").removeSuffix(".jpg")
                if (id !in alive) f.delete()
            }
    }
}
