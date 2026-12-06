package app.orchard.tv.apps

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.core.content.edit
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import app.orchard.tv.wallpaper.Images
import java.io.File
import java.io.InputStream

/**
 * Pictures the owner chose for app tiles, sent from the phone page. Each is cropped to the tile's
 * 16:9 and kept by package name in files/icons; a tile with one draws it instead of the app's own
 * artwork (AppCatalog). Only the owner's own uploads live here, and removing one only ever deletes
 * that app's file.
 */
object CustomIcons {
    /** 1280×720: sharp on a 4K UI's 704 px tile, small enough to decode on every app reload. */
    private const val W = 1280
    private const val H = 720

    /** Bumped on every change, so Home reloads its tiles. */
    var version by mutableIntStateOf(0); private set

    /**
     * Told of every change on the main thread, even while Home's Compose window is stopped (an
     * upload from the phone, PR #997). A plain callback: this file is shared with Lite, which has
     * no coroutines.
     */
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    fun onChange(listener: () -> Unit) { listeners += listener }

    fun removeOnChange(listener: () -> Unit) { listeners -= listener }

    private lateinit var dir: File
    private lateinit var prefs: SharedPreferences

    fun init(context: Context) {
        if (::dir.isInitialized) return
        dir = File(context.filesDir, "icons").apply { mkdirs() }
        prefs = context.applicationContext.getSharedPreferences("custom_icons", Context.MODE_PRIVATE)
    }

    /** By package name; a pinned input's key holds slashes, so it goes by a hash of the key. */
    private fun fileFor(pkg: String) = if (isValidKey(pkg)) File(dir, "$pkg.png") else File(dir, "input-${hash(pkg)}.png")

    private fun hash(key: String): String =
        java.security.MessageDigest.getInstance("SHA-1").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun isOff(pkg: String): Boolean =
        ::prefs.isInitialized && pkg in prefs.getStringSet("custom_off", emptySet())!!

    /** 上传图文件是否仍在电视上(不论当前是否启用): 手机端候选要保留它, 允许切回。 */
    fun saved(pkg: String): Boolean = ::dir.isInitialized && fileFor(pkg).exists()

    /** 当前是否启用这张上传图(文件在且未被停用)。 */
    fun active(pkg: String): Boolean = saved(pkg) && !isOff(pkg)

    /** 沿用旧名: 取图/菜单判定是否用上传图, 等价于 [active]。 */
    fun has(pkg: String): Boolean = active(pkg)

    /** 停用上传图但保留文件(手机端切到自带/精选图时调用); 候选仍在, 可再启用。 */
    fun disable(pkg: String) {
        if (::prefs.isInitialized) prefs.edit { putStringSet("custom_off", prefs.getStringSet("custom_off", emptySet())!! + pkg) }
    }

    /** 重新启用已保存的上传图。 */
    fun enable(pkg: String) {
        if (::prefs.isInitialized) prefs.edit { putStringSet("custom_off", prefs.getStringSet("custom_off", emptySet())!! - pkg) }
    }

    /** When the app's picture last changed; 0 without one. Part of the tile cache's key. */
    fun stamp(pkg: String): Long =
        (if (::dir.isInitialized) fileFor(pkg).lastModified() else 0L) + if (isOff(pkg)) 1L else 0L

    /** The app's picture at tile size, or null. Off the main thread. */
    fun load(pkg: String): Bitmap? = if (active(pkg)) BitmapFactory.decodeFile(fileFor(pkg).path) else null

    /** 解码已保存的上传图(不论当前是否启用), 供手机端候选缩略图预览。 */
    fun loadSaved(pkg: String): Bitmap? = if (saved(pkg)) BitmapFactory.decodeFile(fileFor(pkg).path) else null

    /** Stores [input] as the app's picture. Off the main thread; false if it is not an image. */
    fun save(pkg: String, input: InputStream, cacheDir: File): Boolean {
        val tmp = File.createTempFile("icon", ".bin", cacheDir)
        return try {
            tmp.outputStream().use { input.copyTo(it) }
            val bmp = Images.decodeCover(tmp, W, H) ?: return false
            fileFor(pkg).outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bmp.recycle()
            enable(pkg)
            true
        } finally {
            tmp.delete()
        }
    }

    fun clear(pkg: String) {
        fileFor(pkg).delete()
        enable(pkg)
    }

    /** Called on the main thread after a save or clear. */
    fun changed() {
        version++
        for (listener in listeners) listener()
    }

    /** A package name, kept as a plain file name. */
    fun isValidKey(pkg: String): Boolean = Regex("^[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+$").matches(pkg)
}
