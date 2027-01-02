package app.orchard.tv.apps

import android.graphics.Bitmap

/**
 * 直播卡片头像解码位图的内存缓存。
 *
 * 切换分组、来回进出关注列表时, 菜单卡片是重新组合的, 原先每路都要重新 decodeFile;
 * 解码这几帧里卡片先落到白色兜底槽, 头像出来后才盖住, 就是一闪的白块。已解码过的头像
 * 按 id 留在这里, 二次进入直接复用, 不再重新解码。
 *
 * 按字节数做 LRU 淘汰(上限 [MAX_BYTES]); 低内存由 MainActivity onTrimMemory 调 [trimMemory] 清空。
 * 缓存只持有解码后的源位图, 卡片合成位图(TileArt.back)仍走 TileFaces 那套栅格缓存, 不在此回收。
 */
object LiveArtCache {
    private const val MAX_BYTES = 100L * 1024 * 1024

    // accessOrder=true: 按访问顺序排, 淘汰最久未用的那一路。
    private val cache = LinkedHashMap<String, Bitmap>(16, 0.75f, true)
    private var bytes = 0L

    @Synchronized
    fun get(id: String): Bitmap? = cache[id]?.takeIf { !it.isRecycled }

    @Synchronized
    fun put(id: String, bmp: Bitmap) {
        if (bmp.isRecycled) return
        val add = bmp.byteCount.toLong()
        cache.remove(id)?.let { bytes -= it.byteCount.toLong(); it.recycle() }
        while (bytes + add > MAX_BYTES && cache.isNotEmpty()) {
            val oldKey = cache.keys.iterator().next()
            val old = cache.remove(oldKey)
            old?.let { bytes -= it.byteCount.toLong(); it.recycle() }
        }
        cache[id] = bmp
        bytes += add
    }

    @Synchronized
    fun trimMemory() {
        for (b in cache.values) b.recycle()
        cache.clear()
        bytes = 0L
    }
}
