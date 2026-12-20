package app.orchard.tv.wallpaper

import android.content.Context
import android.media.MediaMetadataRetriever
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.UUID

data class ScreensaverVideo(val id: String, val name: String, val file: File)

/** 上传结果: film 非空即入库成功; reason 为拒收/失败原因(可空), 透传给手机页提示。 */
data class VideoImport(val film: ScreensaverVideo?, val reason: String?)

/** The owner's local films. No videos are bundled with Aerial or fetched from a third-party host. */
object ScreensaverVideos {
    /** Under 2^31, so a film never reaches a path that counts bytes in an int. */
    const val MAX_FILE_BYTES = 2_000_000_000L
    /** Always left free on the TV, whatever the films' share allows. */
    private const val KEEP_FREE_BYTES = 1024L * 1024 * 1024
    private const val MAX_VIDEOS = 64
    private val idPattern = Regex("[a-f0-9]{32}")

    private fun directory(context: Context) = File(context.filesDir, "screensaver-videos").apply { mkdirs() }

    internal fun validId(id: String): Boolean = idPattern.matches(id)

    /** 一片的目录；id 不合法或是空壳目录时 null。 */
    internal fun dirOf(context: Context, id: String): File? =
        if (!idPattern.matches(id)) null else File(directory(context), id).takeIf { it.isDirectory }

    /** 一片的 info.json（名字 + 规格 + 降档状态），读不到时 null。 */
    @Synchronized
    internal fun info(context: Context, id: String): JSONObject? {
        val dir = dirOf(context, id) ?: return null
        return runCatching { JSONObject(File(dir, "info.json").readText()) }.getOrNull()
    }

    /** 写回 info.json（名字、规格、降档状态同在一处，别处读到的永远是整份）。 */
    @Synchronized
    internal fun saveInfo(context: Context, id: String, info: JSONObject): Boolean {
        val dir = dirOf(context, id) ?: return false
        return runCatching { File(dir, "info.json").writeText(info.toString()) }.isSuccess
    }

    /** Call off the main thread, including when assembling the phone page's state. */
    @Synchronized
    fun all(context: Context): List<ScreensaverVideo> = directory(context).listFiles().orEmpty()
        .filter { it.isDirectory && idPattern.matches(it.name) }
        .mapNotNull { dir ->
            runCatching {
                val file = File(dir, "video.mp4").takeIf { it.isFile && it.length() > 0 } ?: return@runCatching null
                val name = JSONObject(File(dir, "info.json").readText()).getString("name")
                ScreensaverVideo(dir.name, name, file)
            }.getOrNull()
        }.sortedBy { it.id }

    /**
     * How large one more film may be (issue #1164; 512 MB in all before). The films may take half of
     * the room they and the free space make together, never the last [KEEP_FREE_BYTES]: the owner
     * chose them, unlike the aerial cache, which takes a quarter and evicts itself. [pending] is an
     * upload already written to the same storage, so its bytes count as free.
     */
    fun room(context: Context, pending: Long = 0): Long {
        val films = all(context)
        if (films.size >= MAX_VIDEOS) return 0
        val stored = films.sumOf { it.file.length() }
        val free = directory(context).usableSpace + pending
        return minOf((free + stored) / 2 - stored, free - KEEP_FREE_BYTES, MAX_FILE_BYTES).coerceAtLeast(0)
    }

    /**
     * A film sent as the request body, [length] bytes, written straight into the library's directory:
     * no copy in the cache, so a 2 GB film needs 2 GB free, not 4 (#1164). Returns null, having read
     * nothing, when it cannot fit. The lock is not held while the bytes arrive.
     */
    fun receive(context: Context, input: InputStream, length: Long, name: String): VideoImport {
        if (titleOf(name) == null) return VideoImport(null, "name")
        if (length <= 0 || length > room(context)) return VideoImport(null, "size")
        val part = File(directory(context), "import-${UUID.randomUUID().toString().replace("-", "")}.part")
        return try {
            part.outputStream().use { out ->
                val buffer = ByteArray(256 * 1024)
                var left = length
                while (left > 0) {
                    val n = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                    if (n < 0) return VideoImport(null, "broken")
                    out.write(buffer, 0, n)
                    left -= n
                }
            }
            add(context, part, name)
        } catch (e: IOException) {
            Log.w("AerialVideos", "screensaver video upload broke off", e)
            VideoImport(null, "broken")
        } finally { part.delete() }
    }

    /** The upload is already on disk and is taken over. Validate it first, and publish a complete directory. */
    @Synchronized
    fun add(context: Context, upload: File, name: String): VideoImport {
        val root = directory(context)
        // Only abandoned imports, never a film that has been published or one being copied now.
        root.listFiles()?.filter { it.name.startsWith("import-") && it.lastModified() < System.currentTimeMillis() - 3_600_000 }
            ?.forEach { it.deleteRecursively() }
        val size = upload.length()
        if (size <= 0 || size > room(context, pending = size)) return VideoImport(null, "size")
        val title = titleOf(name) ?: return VideoImport(null, "name")
        val metadata = MediaMetadataRetriever()
        // 规格随片一起记进 info.json: 降档(6.67 起上传即按硬件转)要看画幅/码率, 不必每次重新读片。
        var width = 0
        var height = 0
        var bitrate = 0
        var duration = 0L
        val valid = try {
            metadata.setDataSource(upload.absolutePath)
            runCatching {
                width = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                height = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                bitrate = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toIntOrNull() ?: 0
                duration = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            }
            metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes" && duration > 0
        } catch (_: Exception) { false } finally { runCatching { metadata.release() } } || hasVideoTrack(upload)
        if (!valid) {
            Log.w("AerialVideos", "screensaver video refused: no video track found in $size bytes")
            return VideoImport(null, "notrack")
        }
        // 6.71 起: 分辨率超出本机档位（低端 1080p / 高端 4K）直接拒收, 不再交后台转码。
        if (FilmOptimizer.overSize(context, width, height)) {
            Log.w("AerialVideos", "screensaver video refused: over-res ${width}x${height}")
            return VideoImport(null, "oversize")
        }

        val id = UUID.randomUUID().toString().replace("-", "")
        val staging = File(root, "import-$id")
        val target = File(root, id)
        return try {
            check(staging.mkdir())
            // The upload is already on the same volume: moving it saves writing up to 2 GB again on
            // a TV's slow storage. Copy where it cannot move.
            val film = File(staging, "video.mp4")
            if (!upload.renameTo(film)) upload.copyTo(film)
            File(staging, "info.json").writeText(
                JSONObject().put("name", title)
                    .put("w", width).put("h", height).put("br", bitrate).put("dur", duration)
                    .toString()
            )
            check(staging.renameTo(target))
            VideoImport(ScreensaverVideo(id, title, File(target, "video.mp4")), null)
        } catch (e: Exception) {
            Log.w("AerialVideos", "could not store a screensaver video", e)
            VideoImport(null, "store")
        } finally { staging.deleteRecursively() }
    }

    /**
     * The container's own reading, for TVs whose MediaMetadataRetriever reads nothing: Skyworth
     * 8H93 G720S (HiSilicon V600, Android 5.0) refused every film, even a 2 s baseline H.264
     * MP4, while its player plays them (issue #1558, the reporter's logcat).
     */
    private fun hasVideoTrack(file: File): Boolean {
        // Shared with Lite, which runs from Android 4.0; MediaExtractor came in 4.1.
        if (android.os.Build.VERSION.SDK_INT < 16) return false
        val extractor = android.media.MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            (0 until extractor.trackCount).any {
                extractor.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("video/") == true
            }
        } catch (_: Exception) { false } finally { runCatching { extractor.release() } }
    }

    @Synchronized
    fun delete(context: Context, id: String): Boolean {
        if (!idPattern.matches(id)) return false
        val dir = File(directory(context), id)
        return dir.isDirectory && dir.deleteRecursively()
    }

    /** Rename a film's display name kept beside it; the file itself is untouched. */
    @Synchronized
    fun rename(context: Context, id: String, name: String): Boolean {
        if (!idPattern.matches(id)) return false
        val dir = File(directory(context), id)
        val info = File(dir, "info.json").takeIf { it.isFile } ?: return false
        val clean = name.trim().ifBlank { return false }
        val obj = runCatching { JSONObject(info.readText()) }.getOrElse { JSONObject() }
        obj.put("name", clean)
        info.writeText(obj.toString())
        return true
    }

    private const val MAX_TITLE_LENGTH = 120

    /**
     * The film's title from the uploaded file's [name], or null if it is no MP4 or MOV. The
     * extension is read before the title is cut to [MAX_TITLE_LENGTH]: cut first, a long name lost
     * its .mp4 and the film was refused (found by geitezhang, PR #1033).
     */
    internal fun titleOf(name: String): String? {
        val fileName = name.substringAfterLast('/').substringAfterLast('\\')
        val dot = fileName.lastIndexOf('.')
        if (dot <= 0) return null
        val extension = fileName.substring(dot)
        if (extension.lowercase() !in setOf(".mp4", ".mov")) return null
        var end = minOf(dot, MAX_TITLE_LENGTH - extension.length)
        // Never through a surrogate pair: half a character cannot be stored.
        if (end in 1 until dot && Character.isHighSurrogate(fileName[end - 1])) end--
        return fileName.substring(0, end) + extension
    }
}
