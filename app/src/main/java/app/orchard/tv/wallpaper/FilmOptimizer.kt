package app.orchard.tv.wallpaper

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import app.orchard.tv.system.DiagLog
import app.orchard.tv.system.DeviceClass
import app.orchard.tv.ui.home.HomeVideo
import java.io.File
import org.json.JSONObject
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * 导入期按硬件智能降档（6.67 起）。
 *
 * 由来：本地壁纸是单轨 MP4，没有低清备选轨，media3 也不能对单轨做解码分辨率缩放 —— 播放端能做的
 * 只有"认出扛不住的片并跳过"（6.66 的预判拉黑/掉队移出）。真正的降档只能落在文件上：上传的那一刻
 * 就按本机硬件档位把片转成这台电视放得动的规格，存量片在启动后补转，转好即原地替换、回到轮播。
 *
 * 档位：低性能盒子（DeviceClass.lowEnd，如 DBBOX-A2 全志 1960MB）封顶 1080p / 7.5 Mbps —— 实测
 * 1080p 7.5 Mbps 在这台盒子上能播满，1440p 22.6 Mbps 解不动、音频主时钟先跑完（音画不同步）；
 * 其余机型封顶 4K / 20 Mbps，只压真正超标的片。
 *
 * 转码：MediaExtractor → 硬解(优先) → 编码器输入 surface（顺带缩放）→ 硬编 H.264 → MediaMuxer。
 * 音轨只有 AAC 能原样搬进 MP4，别的编码不动原片（不拿声音换流畅），仍由播放侧兜底。
 */
object FilmOptimizer {

    /** 本机放得动的档位：画幅长边上限与码率上限。 */
    internal data class Profile(val maxLong: Int, val bitrate: Int, val fps: Int)

    internal fun profile(context: Context): Profile =
        if (DeviceClass.lowEnd(context)) Profile(1920, 7_500_000, 30)
        else Profile(3840, 20_000_000, 30)

    /** 仅按分辨率判断：长边是否超出本机档位（低端 1080p / 高端 4K）。规格读不到(w/h=0)不拦。 */
    fun overSize(context: Context, w: Int, h: Int): Boolean {
        val long = maxOf(w, h)
        return long > 0 && long > profile(context).maxLong
    }

    /** 一片的降档任务: [force] 是播放时实测扛不住的片, 已经达标也要再压一档。 */
    private data class Job(val id: String, val force: Boolean)

    private val queue = ConcurrentLinkedQueue<Job>()
    private val running = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())
    private var worker: Thread? = null

    /** 正在降档/排队中的片 id, 手机页显示用。 */
    fun busy(id: String): Boolean = id in running || queue.any { it.id == id }

    /**
     * 上传成功后调用：把这片交给后台降档。转码慢（低端盒子上接近倍速），绝不占上传请求的时间 ——
     * 手机页先拿到"已保存"，片上电视后由后台转完再替换。
     */
    fun enqueue(context: Context, id: String, force: Boolean = false) {
        val app = context.applicationContext
        if (!ScreensaverVideos.validId(id)) return
        if (id in running || queue.any { it.id == id }) return
        queue.add(Job(id, force))
        start(app)
    }

    /** 进程起来时补一遍：6.67 之前上传的片也按本机硬件降档。已达标/已转过/放弃的片直接跳过。 */
    fun migrate(context: Context) {
        val app = context.applicationContext
        Thread {
            runCatching {
                // 6.71 一次性清理: 分辨率超出本机档位的存量片永久删除（只判长边, 码率不参与）。
                // 标记落 prefs, 只跑一次; 将来阈值变了把 cleanedKey 升一档再清。
                val sp = app.getSharedPreferences("film-optimizer", Context.MODE_PRIVATE)
                val cleanedKey = "delete-oversize-v1"
                if (!sp.getBoolean(cleanedKey, false)) {
                    var removed = 0
                    ScreensaverVideos.all(app).forEach { film ->
                        val info = ScreensaverVideos.info(app, film.id)
                        val w = info?.optInt("w", 0) ?: 0
                        val h = info?.optInt("h", 0) ?: 0
                        if (overSize(app, w, h) && ScreensaverVideos.delete(app, film.id)) removed++
                    }
                    sp.edit().putBoolean(cleanedKey, true).apply()
                    DiagLog.i("超档片清理: 永久删除 $removed 片（分辨率超本机档位）")
                }
                val films = ScreensaverVideos.all(app)
                if (films.isEmpty()) return@runCatching
                val counts = films.count { ScreensaverVideos.info(app, it.id)?.optBoolean("opt_skip", false) != true }
                DiagLog.i("视频降档迁移: 片库 ${films.size} 片, 待核 $counts 片, 档位 ${profile(app).let { "${it.maxLong}p/${it.bitrate / 1000}kbps" }}")
                // 无条件列一遍本机 AVC 编码器: 失败片被 opt_skip 后不再走转码, 不能只在转码失败时才 dump,
                // 否则黑盒子上有没有软编、上限画幅、是否支持 surface 永远采不到。
                dumpEncoders()
                films.forEach { enqueue(app, it.id) }
            }.onFailure { DiagLog.e("视频降档迁移失败", it) }
        }.apply { name = "film-migrate"; isDaemon = true; priority = Thread.MIN_PRIORITY }.start()
    }

    @Synchronized
    private fun start(app: Context) {
        if (worker?.isAlive == true) return
        worker = Thread { drain(app) }.apply {
            name = "film-optimizer"
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }.also { it.start() }
    }

    private fun drain(app: Context) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
        while (true) {
            val job = queue.poll() ?: break
            val id = job.id
            running.add(id)
            try {
                optimize(app, id, job.force)
            } catch (t: Throwable) {
                DiagLog.e("视频降档异常 $id", t)
            } finally {
                running.remove(id)
                // 两片之间让一让：转码吃满解码器/编码器，连着跑会把桌面上的播放挤掉。
                Thread.sleep(2_000)
            }
        }
    }

    private fun optimize(app: Context, id: String, force: Boolean = false) {
        val dir = ScreensaverVideos.dirOf(app, id) ?: return
        val film = File(dir, "video.mp4")
        if (!film.isFile || film.length() <= 0) return
        // 名字就存在 info.json 里: 读不到就不动这片, 免得回写时把名字写没了(片会从库里消失)。
        val info = ScreensaverVideos.info(app, id) ?: return
        if (info.optBoolean("opt_skip", false)) return
        // 播放实测扛不住的片只强压一档: 压过还是掉队, 就不再反复转(留着给播放侧兜底)。
        if (force && info.optInt("opt_force", 0) >= 1) return
        val p = profile(app)

        var w = info.optInt("w", 0)
        var h = info.optInt("h", 0)
        var br = info.optInt("br", 0)
        if (w <= 0 || h <= 0 || br <= 0) {
            val facts = facts(film) ?: return
            if (w <= 0 || h <= 0) { w = facts.first; h = facts.second }
            if (br <= 0) br = facts.third
            info.put("w", w).put("h", h).put("br", br)
            ScreensaverVideos.saveInfo(app, id, info)
        }
        val overBudget = needs(w, h, br, p)
        // 达标了也没别的事; 只有播放时实测扛不住(force)的片才再压一档。
        if (!overBudget && !force) return

        val durationMs = durationOf(film)
        val target = pickTarget(w, h, br, p, force)
        if (target == null) {
            DiagLog.i("视频降档失败 $id: 本机没有能编对应画幅的 H.264 编码器")
            fail(app, id, info)
            return
        }
        val tw = target.tw
        val th = target.th
        val outBr = target.br
        val expect = (outBr / 8L) * (durationMs / 1000).coerceAtLeast(1) + 8L * 1024 * 1024
        if (dir.usableSpace < expect + 128L * 1024 * 1024) {
            DiagLog.i("视频降档跳过 $id: 空间不足(需约 ${expect / (1 shl 20)}MB, 可用 ${dir.usableSpace / (1 shl 20)}MB)")
            return
        }

        // 转码时壁纸正在播就先等一等（最多 60s），别把眼前正在放的片卡住。
        waitForQuiet(60_000)

        DiagLog.i("视频降档开始 $id ${w}x${h}@${br / 1000}kbps 片长=${durationMs}ms -> ${tw}x${th}@${outBr / 1000}kbps 体积=${film.length()}")
        val started = SystemClock.elapsedRealtime()
        val dst = File(dir, "video.opt.mp4")
        dst.delete()
        val reason = transcode(film, dst, tw, th, outBr, p.fps, target.enc)
        if (reason != null) {
            dst.delete()
            DiagLog.i("视频降档失败 $id: $reason (${SystemClock.elapsedRealtime() - started}ms)")
            fail(app, id, info)
            return
        }
        val bad = verify(dst, tw, th, durationMs)
        if (bad != null) {
            dst.delete()
            DiagLog.i("视频降档产物不合格 $id: $bad")
            fail(app, id, info)
            return
        }
        // 同目录 rename 原子替换：正在播的播放器握着旧文件的 fd，播完这轮下次打开就是新片。
        val before = film.length()
        if (!(dst.renameTo(film) || (film.delete() && dst.renameTo(film)))) {
            dst.delete()
            DiagLog.i("视频降档替换失败 $id")
            fail(app, id, info)
            return
        }
        val after = film.length()
        info.put("w", tw).put("h", th).put("br", outBr)
            .put("opt", "${tw}x${th}").put("opt_from", "${w}x${h}")
            .remove("opt_fail")
        if (force) info.put("opt_force", info.optInt("opt_force", 0) + 1)
        ScreensaverVideos.saveInfo(app, id, info)
        DiagLog.i("视频降档完成 $id ${w}x${h}@${br / 1000}kbps -> ${tw}x${th}@${outBr / 1000}kbps " +
            "体积 ${before}->${after} 用时=${SystemClock.elapsedRealtime() - started}ms")
        // 转过之后这片就不在黑名单里挡着了，下一轮组片单放进来。
        Handler(Looper.getMainLooper()).post {
            runCatching { HomeVideo.onHome?.badFilms?.remove(id) }
            runCatching { Wallpapers.videosChanged() }
        }
    }

    private fun fail(app: Context, id: String, info: JSONObject) {
        val fails = info.optInt("opt_fail", 0) + 1
        info.put("opt_fail", fails)
        if (fails >= 3) info.put("opt_skip", true)
        ScreensaverVideos.saveInfo(app, id, info)
    }

    private fun waitForQuiet(maxMs: Long) {
        val until = SystemClock.elapsedRealtime() + maxMs
        while (SystemClock.elapsedRealtime() < until) {
            val playing = HomeVideo.onHome?.playing == true
            if (!playing) return
            Thread.sleep(2_000)
        }
    }

    /** 需要降档: 画幅长边超档位, 或码率明显超（1.5 倍起压）。 */
    internal fun needs(w: Int, h: Int, br: Int, p: Profile): Boolean {
        if (w <= 0 || h <= 0) return false
        if (maxOf(w, h) > p.maxLong) return true
        return br > 0 && br > p.bitrate * 3 / 2
    }

    /** 等比缩到长边 [maxLong], 宽高取偶数（编码器要 2 对齐）。 */
    internal fun fit(w: Int, h: Int, maxLong: Int): Pair<Int, Int> {
        val long = maxOf(w, h)
        if (long <= maxLong || long <= 0) return (w / 2 * 2).coerceAtLeast(2) to (h / 2 * 2).coerceAtLeast(2)
        val k = maxLong.toDouble() / long
        val tw = ((w * k).toInt() / 2 * 2).coerceAtLeast(2)
        val th = ((h * k).toInt() / 2 * 2).coerceAtLeast(2)
        return tw to th
    }

    /** 目标码率: 按像素折算出缩小后的码率, 不超过本机档位, 不低于 2 Mbps（再低就糊）。 */
    internal fun bitrateFor(w: Int, h: Int, srcBr: Int, tw: Int, th: Int, cap: Int): Int {
        if (srcBr <= 0) return cap
        val scaled = (srcBr.toDouble() * tw * th / (w.toDouble() * h)).toLong()
        return minOf(cap.toLong(), scaled).coerceAtLeast(2_000_000L).toInt()
    }

    // ---- 片源规格 ----

    private fun facts(file: File): Triple<Int, Int, Int>? {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(file.absolutePath)
            val w = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val h = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val br = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toIntOrNull() ?: 0
            if (w <= 0 || h <= 0) null else Triple(w, h, br)
        } catch (_: Exception) {
            null
        } finally {
            runCatching { mmr.release() }
        }
    }

    private fun durationOf(file: File): Long {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(file.absolutePath)
            mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (_: Exception) {
            0L
        } finally {
            runCatching { mmr.release() }
        }
    }

    /** 产物自检: 有视频轨、画幅对得上、片长没被截断、首帧能解出来。 */
    private fun verify(dst: File, tw: Int, th: Int, srcDurationMs: Long): String? {
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(dst.absolutePath)
            if (mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) != "yes") return "无视频轨"
            val w = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val h = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            if (w != tw || h != th) return "画幅 ${w}x${h} 与目标 ${tw}x${th} 不符"
            val dur = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            if (srcDurationMs > 0 && dur < srcDurationMs * 8 / 10) return "片长 $dur ms 短于原片 $srcDurationMs ms"
            if (mmr.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) == null) return "首帧解不出"
            return null
        } catch (e: Exception) {
            return "自检异常 ${e.javaClass.simpleName}"
        } finally {
            runCatching { mmr.release() }
        }
    }

    // ---- 转码 ----

    /**
     * 解码 → 编码器 surface（缩放在这里发生）→ 硬编 H.264 → muxer。成功返回 null, 失败返回原因。
     * 音轨 AAC 原样搬；别的编码在进来之前就被挡掉了（不牺牲声音）。
     */
    private fun transcode(src: File, dst: File, tw: Int, th: Int, bitrate: Int, fps: Int, encInfo: MediaCodecInfo): String? {
        val cleanup = ArrayList<() -> Unit>()
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        try {
            val videoEx = MediaExtractor()
            cleanup += { runCatching { videoEx.release() } }
            videoEx.setDataSource(src.absolutePath)
            var vTrack = -1
            var vFormat: MediaFormat? = null
            for (i in 0 until videoEx.trackCount) {
                val f = videoEx.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                    vTrack = i; vFormat = f; break
                }
            }
            if (vTrack < 0 || vFormat == null) return "无视频轨"
            val vFmt = vFormat
            val vMime = vFmt.getString(MediaFormat.KEY_MIME) ?: return "视频轨无编码"

            // 音轨: 只有 AAC 能直拷进 MP4；别的声音编码宁可不动原片。
            val audioEx = MediaExtractor()
            cleanup += { runCatching { audioEx.release() } }
            audioEx.setDataSource(src.absolutePath)
            var aTrack = -1
            var aFormat: MediaFormat? = null
            var otherAudio: String? = null
            for (i in 0 until audioEx.trackCount) {
                val f = audioEx.getTrackFormat(i)
                val m = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (!m.startsWith("audio/")) continue
                if (m == MediaFormat.MIMETYPE_AUDIO_AAC) { aTrack = i; aFormat = f } else if (otherAudio == null) otherAudio = m
            }
            if (aTrack < 0 && otherAudio != null) return "音轨 $otherAudio 不能直拷"

            val enc = MediaCodec.createByCodecName(encInfo.name)
            cleanup += { runCatching { enc.stop() }; runCatching { enc.release() } }
            val dec = MediaCodec.createDecoderByType(vMime)
            cleanup += { runCatching { dec.stop() }; runCatching { dec.release() } }

            val encFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, tw, th).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps.coerceAtLeast(15))
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            enc.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val inputSurface = enc.createInputSurface()
            cleanup += { runCatching { inputSurface.release() } }
            enc.start()
            dec.configure(vFmt, inputSurface, null, 0)
            dec.start()

            val mx = MediaMuxer(dst.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            // 手机竖拍的片带旋转元数据: 解码 surface 出来的是未旋转的帧, 画幅对得上, 但旋转得写回
            // 输出, 否则转完就躺着放了(setOrientationHint 必须在 start 之前)。
            val rotation = runCatching {
                if (vFmt.containsKey("rotation-degrees")) vFmt.getInteger("rotation-degrees") else 0
            }.getOrDefault(0)
            if (rotation != 0) runCatching { mx.setOrientationHint(rotation) }
            muxer = mx
            cleanup += { runCatching { if (muxerStarted) mx.stop() }; runCatching { mx.release() } }

            val durationMs = durationOf(src)
            val deadline = SystemClock.elapsedRealtime() + maxOf(120_000L, durationMs * 10)
            val info = MediaCodec.BufferInfo()
            val readBuffer = java.nio.ByteBuffer.allocateDirect(256 * 1024)
            var inputDone = false
            var decodeDone = false
            var encodeDone = false
            var frames = 0
            var videoTrack = -1
            var audioTrack = -1
            var audioQueued = false

            videoEx.selectTrack(vTrack)
            while (!encodeDone) {
                if (SystemClock.elapsedRealtime() > deadline) return "超时(frames=$frames)"

                if (!inputDone) {
                    val inIdx = dec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buf = dec.getInputBuffer(inIdx)
                        val size = if (buf == null) -1 else videoEx.readSampleData(buf, 0)
                        if (size < 0) {
                            dec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            dec.queueInputBuffer(inIdx, 0, size, videoEx.sampleTime, 0)
                            videoEx.advance()
                        }
                    }
                }

                if (!decodeDone) {
                    val outIdx = dec.dequeueOutputBuffer(info, 10_000)
                    if (outIdx >= 0) {
                        // surface 输出: 这一帧交给编码器 surface（缩放也在这一步完成）
                        dec.releaseOutputBuffer(outIdx, true)
                        frames++
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            decodeDone = true
                            enc.signalEndOfInputStream()
                        }
                    }
                }

                var spinning = true
                while (spinning) {
                    val outIdx = enc.dequeueOutputBuffer(info, 10_000)
                    when {
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (!muxerStarted) {
                                // 先加音轨再加视频轨: 两条都必须在 start 之前。
                                if (aFormat != null) {
                                    audioTrack = runCatching { mx.addTrack(aFormat) }.getOrElse {
                                        DiagLog.i("视频降档: 音轨 ${aFormat.getString(MediaFormat.KEY_MIME)} 加不进 MP4, 本片不留声")
                                        -1
                                    }
                                }
                                videoTrack = mx.addTrack(enc.outputFormat)
                                mx.start()
                                muxerStarted = true
                                if (aTrack >= 0 && audioTrack >= 0 && !audioQueued) {
                                    audioQueued = true
                                    copyAudio(audioEx, aTrack, mx, audioTrack, readBuffer)
                                }
                            }
                        }
                        outIdx >= 0 -> {
                            val buf = enc.getOutputBuffer(outIdx)
                            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                            if (buf != null && info.size > 0) {
                                buf.position(info.offset)
                                buf.limit(info.offset + info.size)
                                if (muxerStarted && videoTrack >= 0) mx.writeSampleData(videoTrack, buf, info)
                            }
                            enc.releaseOutputBuffer(outIdx, false)
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                                encodeDone = true
                                spinning = false
                            }
                        }
                        else -> spinning = false
                    }
                }
            }
            if (!muxerStarted) return "编码器没有给出输出格式"
            if (frames <= 0) return "没有解出任何帧"
            // 没音频轨的片也要走一次（上面 audioQueued 只在有音轨时置位，这里不重复搬）。
            DiagLog.i("视频降档: 编码器 ${encInfo.name} 解出 $frames 帧")
            return null
        } catch (t: Throwable) {
            return "${t.javaClass.simpleName}: ${t.message}"
        } finally {
            cleanup.asReversed().forEach { runCatching { it() } }
        }
    }

    /** 音轨样本原样搬进 muxer：AAC 不解不编, 只搬字节和时间戳。 */
    private fun copyAudio(ex: MediaExtractor, track: Int, muxer: MediaMuxer, outTrack: Int, buffer: java.nio.ByteBuffer) {
        ex.selectTrack(track)
        val info = MediaCodec.BufferInfo()
        while (true) {
            val size = ex.readSampleData(buffer, 0)
            if (size < 0) break
            buffer.position(0)
            buffer.limit(size)
            info.set(0, size, ex.sampleTime, if (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
            muxer.writeSampleData(outTrack, buffer, info)
            ex.advance()
        }
    }

    /** 本机 H.264 编码器，硬编优先；编不了这个画幅就交给调用方换小档。 */
    private fun pickEncoder(tw: Int, th: Int): MediaCodecInfo? {
        val infos = runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { it.isEncoder && it.supportedTypes.any { t -> t.equals(MediaFormat.MIMETYPE_VIDEO_AVC, true) } }
        }.getOrDefault(emptyList())
        fun usable(info: MediaCodecInfo): Boolean = runCatching {
            val caps = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
            if (!caps.colorFormats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)) return false
            caps.videoCapabilities?.isSizeSupported(tw, th) == true
        }.getOrDefault(false)
        fun soft(name: String) = name.startsWith("OMX.google.") || name.startsWith("c2.android.") || name.startsWith("c2.google.")
        val ok = infos.filter { usable(it) }
        return ok.firstOrNull { !soft(it.name) } ?: ok.firstOrNull()
    }

    private data class Target(val enc: MediaCodecInfo, val tw: Int, val th: Int, val br: Int)

    /** 由大到小试目标长边, 挑一个本机编码器支持的画幅; 都不支持返回 null。 */
    private fun pickTarget(w: Int, h: Int, br: Int, p: Profile, force: Boolean): Target? {
        val ladder = listOf(p.maxLong, 1280, 854, 640)
        for (long in ladder) {
            val (tw, th) = fit(w, h, long)
            val enc = pickEncoder(tw, th) ?: continue
            val outBr = if (force) {
                minOf(bitrateFor(w, h, br, tw, th, p.bitrate).toLong(), maxOf(3_000_000L, (br / 2).toLong())).toInt()
            } else {
                bitrateFor(w, h, br, tw, th, p.bitrate)
            }
            return Target(enc, tw, th, outBr)
        }
        return null
    }

    /** 列一遍本机 AVC 编码器与上限画幅: 转码失败时落日志, 便于判断是否有软编/可压更小档。 */
    private fun dumpEncoders() {
        runCatching {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { it.isEncoder && it.supportedTypes.any { t -> t.equals(MediaFormat.MIMETYPE_VIDEO_AVC, true) } }
            if (list.isEmpty()) { DiagLog.i("视频降档: 本机无任何 AVC 编码器"); return }
            list.forEach { info ->
                val caps = runCatching { info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC) }.getOrNull()
                val vc = caps?.videoCapabilities
                val wr = vc?.supportedWidths
                val hr = vc?.supportedHeights
                val sf = caps?.colorFormats?.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface) == true
                DiagLog.i("视频降档: 编码器 ${info.name} 软=${info.name.startsWith("OMX.google.") || info.name.startsWith("c2.android.")} 宽=${wr?.lower}..${wr?.upper} 高=${hr?.lower}..${hr?.upper} surface=$sf")
            }
        }
    }
}
