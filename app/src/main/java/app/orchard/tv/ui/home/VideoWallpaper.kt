package app.orchard.tv.ui.home

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.view.SurfaceView
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.mediacodec.DefaultMediaCodecAdapterFactory
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import app.orchard.tv.ui.components.FilmSlot
import app.orchard.tv.settings.AerialSettings
import app.orchard.tv.ui.BootVeil
import app.orchard.tv.system.DiagLog
import app.orchard.tv.ui.theme.Motion
import app.orchard.tv.wallpaper.AerialStream
import app.orchard.tv.wallpaper.FilmOptimizer
import app.orchard.tv.wallpaper.ScreensaverVideos
import app.orchard.tv.wallpaper.Wallpapers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The owner's own videos behind Home (issues #410, #583), sent from the phone page as for the video
 * screensaver: silent, filling the screen, one after another or just the one chosen on a loop (#762). They move when the aerial wallpaper
 * would (LiveWallpaper): on a still shelf, or all the time when set to keep moving. Stopped while
 * Home shows plainly (Control Center, Personalize), the paused film stays; under a frosted panel,
 * after a quiet while, or let go into an app, the frame it stopped on becomes the wallpaper's
 * picture: read off the video plane where the TV allows it, else its key frame decoded in the app,
 * else, once the player has let go, from the file by the media server, else the film's poster.
 */
/**
 * The owner's video wallpaper's player, for the screensaver of their videos that carries it on
 * instead of starting its own (HomeScreen, SaverCarry.Video): left and right step through the
 * wallpaper's own films, in its order; one video chosen starts over.
 */
class HomeVideo {
    internal var player: ExoPlayer? = null

    /** 本会话被判本机解码扛不住的片 id: 组片单时过滤, 掉队判死后移出轮播列表。 */
    internal val badFilms = java.util.concurrent.ConcurrentLinkedQueue<String>()

    /** 记录当前播放器实际选用的解码器名(硬解/软解), 打点读取。 */
    internal var codecTracker: WallpaperCodecTracker? = null

    /** 壁纸是否在播: 后台降档靠它让路(ExoPlayer 只能在主线程读, 所以在这里留一份标志)。 */
    @Volatile internal var playing: Boolean = false

    fun skip(step: Int) {
        val p = player ?: return
        if (step < 0) p.seekToPreviousMediaItem() else p.seekToNextMediaItem()
        if (p.playbackState == Player.STATE_IDLE) p.prepare()
    }

    /** The film and the moment showing now, while a player has it. */
    fun spot(): Pair<String, Long>? = player?.let { p -> p.currentMediaItem?.mediaId?.let { it to p.currentPosition } }

    companion object {
        /** Home's video wallpaper, for a screensaver of the owner's videos that starts on its own. */
        var onHome: HomeVideo? = null

        /**
         * Where a screensaver of the owner's videos over their video wallpaper starts: where the
         * wallpaper's player is (Home's own screensaver, as it opens), else where it was let go
         * (the system's dream, Home paused first), else the picture's moment.
         */
        fun start(): Pair<String, Long>? = onHome?.spot() ?: Wallpapers.videoLeftSpot() ?: Wallpapers.videoSpot()
    }
}

/**
 * The frame a screensaver of the owner's videos over their video wallpaper is at, decoded in the
 * app every few seconds (VideoSaver), so Home comes back on it and the wallpaper goes on from there
 * rather than from where it was before the screensaver, as the aerials do (SaverFrames). By
 * software, off the decoder the screensaver's film holds. A film that cannot be decoded so (4K HEVC
 * past VIDEO_KEY_FRAME_MS, no software decoder) leaves Home as it was.
 */
internal object VideoSaverFrames {
    class Picture(val film: String, val atMs: Long, val prepared: Wallpapers.PreparedFrame)

    @Volatile var latest: Picture? = null

    suspend fun make(context: android.content.Context, film: String, atMs: Long): Picture? {
        val (frame, at) = keyFrameOfVideo(context, film, atMs, Wallpapers.screenW, Wallpapers.screenH) ?: return null
        return Picture(film, at, Wallpapers.prepareLiveFrame(frame))
    }

    /** The screensaver ends: its last picture becomes the wallpaper's, once. On the main thread. */
    fun apply() {
        val pick = latest ?: return
        latest = null
        if (Wallpapers.applyLiveFrame(pick.prepared, pick.film, pick.atMs)) {
            DiagLog.i("视频壁纸: 从屏保回到静帧(${pick.film} 于 ${pick.atMs} ms)")
        }
    }
}

@Composable
fun VideoWallpaper(
    moving: Boolean,
    /** False once Home is behind an app, or a screensaver of its own is up: the decoder goes at once. */
    keep: Boolean,
    /** The screensaver carries the film on: it moves whatever the keys and the idle wait say. */
    hold: Boolean,
    home: HomeVideo,
    /** Nothing over Home that blurs it: the stopped film may stand in for its picture (as LiveWallpaper). */
    standIn: Boolean,
    lastInputAt: Long,
    cover: Animatable<Float, *>,
    /** Home has gone behind an app (not a screensaver): the frame may hold the decoder a moment (leaveOnPicture). */
    behindApp: Boolean = false,
) {
    val context = LocalContext.current
    var player by remember { mutableStateOf<ExoPlayer?>(null) }
    var surface by remember { mutableStateOf<SurfaceView?>(null) }
    var showing by remember { mutableStateOf(false) }
    // The film's width over its height as shown (turned upright), 0 until its first frame says.
    var shape by remember { mutableStateOf(Wallpapers.videoSpot()?.first?.let { filmShapes[it] }) }
    var idle by remember { mutableStateOf(false) }
    LaunchedEffect(lastInputAt, moving) {
        idle = false
        if (!moving) return@LaunchedEffect
        delay(START_AFTER_MS)
        idle = true
    }
    // 壁纸出声开关运行中切换: 同步已在播播放器的增益, 并同步放开/禁用音频轨。
    // 冷启动构造时若开关是关的, AUDIO 轨被禁用; 运行中翻到开若只提音量而不放开轨, 轨仍禁用、选中 0, 依然无声。
    // 遮罩彻底揭下前保持静音。
    LaunchedEffect(AerialSettings.wallpaperSoundOn, BootVeil.settled) {
        player?.let { p ->
            p.volume = if (BootVeil.settled) AerialSettings.wallpaperSoundGain else 0f
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, !AerialSettings.wallpaperSoundOn).build()
            DiagLog.i("视频壁纸声音切换 声音=${AerialSettings.wallpaperSoundOn} 揭幕=${BootVeil.settled} 音量=${p.volume}")
        }
    }
    // 不跟开屏抢: 视频壁纸照常起播(它得在揭开时就已经有画面, 否则揭开后是一片黑 SurfaceView),
    // 真正和动画抢硬件解码的是焦点上的直播预览, 那道门在 ChannelFocusPreview 里。
    val play = moving && (idle || AerialSettings.wallpaperAlwaysMoves) || hold
    val keepNow by rememberUpdatedState(keep)
    val behindAppNow by rememberUpdatedState(behindApp)
    val standInNow by rememberUpdatedState(standIn)
    val lastInputNow by rememberUpdatedState(lastInputAt)
    val scope = rememberCoroutineScope()

    fun release() {
        player?.release()
        player = null
        home.player = null
        home.codecTracker = null
        home.playing = false
        showing = false
        Wallpapers.dropFilmFrost()
    }

    suspend fun open(): ExoPlayer? {
        val allFilms = withContext(Dispatchers.IO) { Wallpapers.videoFilms() }
        if (allFilms.isEmpty()) return null
        val bad = home.badFilms
        // 低性能盒子: 播放前读宽高, 超 1080p 的高负载片直接拉黑(本地单轨无低清备选, 吃力时不必反复卡死)。
        val playable = withContext(Dispatchers.IO) {
            val profile = FilmOptimizer.profile(context)
            allFilms.filter { f ->
                if (f.id in bad) return@filter false
                // 规格优先读 info.json(上传时记下的宽高/码率); 读不到再回退 retriever, 免得盒子上
                // 元数据解析失败时高负载片漏过预判黑名单。
                val info = ScreensaverVideos.info(context, f.id)
                var w = info?.optInt("w", 0) ?: 0
                var h = info?.optInt("h", 0) ?: 0
                val br = info?.optInt("br", 0) ?: 0
                var specSrc = "info"
                if (w <= 0 || h <= 0) {
                    filmSize(f.file).let { w = it.first; h = it.second }
                    specSrc = "retriever"
                    DiagLog.i("视频壁纸规格 info.json 缺失, 回退 retriever ${f.id}")
                }
                // 6.67 起: 超本机档位的片不再只是"这一会话不播", 而是立刻交给后台按硬件降档 ——
                // 转完原地替换、移出黑名单, 下一轮组片单就放回来, 播的是降过档的片。
                // 本机放得动的(非低端机的 1440p)照放不误, 只是顺手交给后台压到档位内。
                if (FilmOptimizer.needs(w, h, br, profile)) {
                    FilmOptimizer.enqueue(context, f.id)
                    if (maxOf(w, h) > profile.maxLong) {
                        if (f.id !in bad) bad.add(f.id)
                        DiagLog.i("视频壁纸高负载片预判拉黑 ${f.id} ${w}x${h} br=${br}kbps src=$specSrc(已交后台降档)")
                        return@filter false
                    }
                }
                true
            }
        }
        // 全部被拉黑时回退全片单, 不至于一片都不播。
        val films = playable.ifEmpty { allFilms }
        // Where the picture on screen, so moving again does not cut to another place.
        val spot = Wallpapers.videoSpot()
        val first = films.indexOfFirst { it.id == spot?.first }
        var rendered = false
        var failures = 0
        // The first film's shape, where it has played before: the view and the scaling are right
        // from its first frame, not after it (TCL MT5879 showed a turned film squeezed for a moment).
        if (first >= 0) filmShapes[films[first].id]?.let { shape = it }
        val tracker = WallpaperCodecTracker(context)
        home.codecTracker = tracker
        return ExoPlayer.Builder(context)
            .setRenderersFactory(tracker.setEnableDecoderFallback(true))
            .build().apply {
            val exo = this
            // 动态壁纸出声: 关=静音; 开=满音量一半; 构造时按当前开关放开/禁用音频轨, 运行中不再重选。
            // 遮罩彻底揭下前壁纸先静音, 揭下后再恢复音量, 避免遮罩期间漏出壁纸声音。
            volume = if (BootVeil.settled) AerialSettings.wallpaperSoundGain else 0f
            trackSelectionParameters = trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, !AerialSettings.wallpaperSoundOn).build()
            repeatMode = Player.REPEAT_MODE_ALL
            // Filled to the edges whatever its shape: a wallpaper has no bars.
            videoScalingMode = scalingFor(shape)
            // Home is drawn over it: the display keeps its rate (see LiveWallpaper).
            videoChangeFrameRateStrategy = C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF
            addListener(object : Player.Listener {
                override fun onRenderedFirstFrame() {
                    rendered = true
                    failures = 0
                    showing = isPlaying
                    val audio = currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
                    val audioSel = audio.sumOf { g -> (0 until g.length).count { g.isTrackSelected(it) } }
                    DiagLog.i("视频壁纸首帧 播放=${isPlaying} pos=${currentPosition} 音轨组=${audio.size} 选中=${audioSel} 音量=${volume} ${wallpaperTrackInfo(exo, tracker.videoDecoder)}")
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    home.playing = isPlaying
                    showing = isPlaying && rendered
                    DiagLog.i("视频壁纸播放态 isPlaying=${isPlaying} rendered=${rendered} pos=${currentPosition} vol=${volume}")
                }

                override fun onPlaybackStateChanged(state: Int) {
                    val st = when (state) {
                        Player.STATE_IDLE -> "IDLE"; Player.STATE_BUFFERING -> "BUFFERING"
                        Player.STATE_READY -> "READY"; Player.STATE_ENDED -> "ENDED"; else -> "?"
                    }
                    DiagLog.i("视频壁纸状态 ${st} 播放=${isPlaying} 加载=${isLoading} pos=${currentPosition} 缓冲=${bufferedPosition} dur=${duration} vol=${volume}")
                }

                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    if (videoSize.width <= 0 || videoSize.height <= 0) return
                    val turned = (videoFormat?.rotationDegrees ?: 0) % 180 != 0
                    val now = FilmShape(videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height, turned)
                    if (now != shape) DiagLog.i("视频壁纸影片 ${videoSize.width}x${videoSize.height}${if (turned) ", 已旋转" else ""}")
                    shape = now
                    currentMediaItem?.mediaId?.let { filmShapes[it] = now }
                    videoScalingMode = scalingFor(now)
                }

                // Playing them in turn where the glass cannot be read off the video: the picture under
                // it stayed the first film's, and so did the glass of the plate and Control Center
                // through every film after it (TCL MT9655, issue #1158). Each film's poster now.
                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    val id = mediaItem?.mediaId ?: return
                    val reasonText = when (reason) {
                        Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT -> "REPEAT"
                        Player.MEDIA_ITEM_TRANSITION_REASON_AUTO -> "AUTO"
                        Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED -> "LIST"
                        Player.MEDIA_ITEM_TRANSITION_REASON_SEEK -> "SEEK"
                        else -> reason.toString()
                    }
                    DiagLog.i("视频壁纸换片 id=${id} reason=${reasonText} idx=${currentMediaItemIndex}/${mediaItemCount}")
                    filmShapes[id]?.let { shape = it; videoScalingMode = scalingFor(it) }
                    if (copyGlassPossible || reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) return
                    scope.launch {
                        val poster = withContext(Dispatchers.IO) { Wallpapers.videoPoster(id, Wallpapers.screenW, Wallpapers.screenH) } ?: return@launch
                        Wallpapers.useLiveFrame(poster, id, 0L)
                        // And the plate's glass while it moves, made once from the first film's picture
                        // (sampleGlass): it kept that film's colours until Control Center was opened
                        // (issue #1158 on 1.81, the reporter on MT9655).
                        Wallpapers.useStillFilmFrost()
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    DiagLog.i("视频壁纸失败 (${error.errorCodeName}) id=${currentMediaItem?.mediaId} pos=${currentPosition} 累计=${failures}")
                    // Behind an app or a screensaver the decoder is theirs: no retry.
                    if (!keepNow) return
                    // The picture rather than the black video plane until a frame comes again; the
                    // film comes back in over it (LaunchedEffect(play)). Black for seconds after each
                    // failure on Hisense VIDAA_TV MTK9652, until the next film played (issue #1251).
                    scope.launch { cover.snapTo(0f) }
                    // The same film again, from where it was: the decoder fails at times as the film
                    // moves again on that TV, and dropping the film for good on any error left the
                    // owner fewer of their videos each time. The next one only after three in a
                    // row (as LiveWallpaper); after six, the picture stays.
                    if (++failures >= 6) return
                    if (failures % 3 == 0 && mediaItemCount > 1) seekToNextMediaItem()
                    prepare()
                }
            })
            setMediaItems(
                films.map { MediaItem.Builder().setUri(it.file.toUri()).setMediaId(it.id).build() },
                first.coerceAtLeast(0),
                if (first >= 0) spot?.second ?: 0L else 0L,
            )
            DiagLog.i("视频壁纸打开 片单=[${films.joinToString(",") { it.id }}] 首=${films.firstOrNull()?.id} 声音=${AerialSettings.wallpaperSoundOn} 音量=${AerialSettings.wallpaperSoundGain} 音频禁用=${!AerialSettings.wallpaperSoundOn}")
            surface?.let { setVideoSurfaceView(it) }
            prepare()
        }
    }

    /**
     * The frame [film] stopped on near [at], at the screen's size, and its moment: copied off the
     * video plane where PixelCopy reads it, else the key frame nearest decoded in the app, which
     * leaves the hardware decoder to the player. The media server's retriever only once the player
     * has let go ([held] false): it needs a hardware decoder too, and as the paused player moved
     * again beside it, it failed (Hisense VIDAA_TV MTK9652, issue #1251); nor where it jams the media
     * server (TCL's extractor, issue #1188). The film's poster last, so the picture is at least the
     * film that played (issue #1158).
     */
    suspend fun frameOf(film: String, at: Long, held: Boolean): Pair<Bitmap, Long>? {
        val w = surface?.width?.takeIf { it > 0 } ?: Wallpapers.screenW
        val h = surface?.height?.takeIf { it > 0 } ?: Wallpapers.screenH
        // The copy is the whole film squeezed to the view's size: only where that is the screen's shape.
        if (held && screenShaped(shape?.shape ?: 0f)) surface?.let { copyFrame(it) }?.let { return it to at }
        keyFrameOfVideo(context, film, at, w, h)?.let { return it }
        return withContext(Dispatchers.IO) {
            (if (held || fileFramesJam(context)) null else fileFrame(context, film, at, w, h))?.let { it to at }
                ?: Wallpapers.videoPoster(film, w, h)?.let { it to at }
        }
    }

    // The picture catching up behind an app (letGo); the film waits for it before it goes on.
    var catchUp by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }

    /**
     * Lets the player go with Home out of sight, and the picture catches up behind it to where the
     * film was: stopped and left standing in (Control Center, then an app from it), no frame had
     * been taken, and Home came back on an older picture with the film starting over from its spot.
     */
    fun letGo() {
        val p = player ?: return
        val film = p.currentMediaItem?.mediaId
        val at = p.currentPosition
        release()
        if (film == null) return
        Wallpapers.leaveVideo(film, at)
        val spot = Wallpapers.videoSpot()
        if (spot?.first == film && kotlin.math.abs(spot.second - at) < SAME_SPOT_MS) return
        catchUp = scope.launch {
            frameOf(film, at, held = false)?.let { (frame, moment) -> Wallpapers.useLiveFrame(frame, film, moment) }
        }
    }

    /**
     * Into an app: stopped on its frame, that frame becomes the picture before the video goes, as
     * the aerial film does (LiveWallpaper.leaveOnPicture). Let go at once, the picture under it was
     * one from an earlier stop, which showed through the app's opening as a flash, and came back
     * on return before this moment's caught up (Xiaomi MiTV-MFFU0, Android 14, one of the owner's
     * videos; issue #891, the reporter's log: the frame of where it was came 0.4-0.6 s after the
     * pause, behind the app). False when no frame came within LEAVE_FRAME_MS: let go as before.
     */
    suspend fun leaveOnPicture(p: ExoPlayer): Boolean {
        p.pause()
        val film = p.currentMediaItem?.mediaId ?: return false
        val at = p.currentPosition
        val started = android.os.SystemClock.elapsedRealtime()
        val frame = withTimeoutOrNull(LEAVE_FRAME_MS) { frameOf(film, at, held = true) } ?: return false
        Wallpapers.showLiveFrame(frame.first)
        cover.snapTo(0f)
        release()
        Wallpapers.leaveVideo(film, at)
        DiagLog.i("video wallpaper left on its frame in ${android.os.SystemClock.elapsedRealtime() - started} ms")
        Wallpapers.useLiveFrame(frame.first, film, frame.second)
        return true
    }

    // The plate's glass over the moving video, where PixelCopy reads it. Not from the file: an
    // owner's video may be 4K HEVC, and a second decoder beside the player's may not be there.
    LaunchedEffect(play, showing) {
        if (!play || !showing) return@LaunchedEffect
        sampleGlass({ player }, canTake = { copyGlassPossible }) { surface?.let { copyGlass(it) } }
    }

    // Let go as Aerial stops, not at the next frame, which does not come then (rememberStops).
    val stops = rememberStops {
        if (player == null) return@rememberStops false
        DiagLog.i("视频壁纸随 Aerial 停止而松手")
        letGo()
        scope.launch { cover.snapTo(0f) }
        true
    }

    LaunchedEffect(play, stops) {
        if (play) {
            // A frame still read from the file behind an app (frameOf, the player let go) holds a
            // hardware decoder: the film waits for it a little rather than fail beside it.
            withTimeoutOrNull(RETRIEVER_WAIT_MS) { while (retrieving) delay(50) }
            catchUp?.let { withTimeoutOrNull(CATCH_UP_WAIT_MS) { it.join() } }
            // Back from a screensaver of these videos: its last picture first, so the film opens
            // there. The dream's window went after Home was back, and a film set to keep moving had
            // opened at its spot from before (TCL MT5879: 17 s into the film, the dream at 38 s).
            if (player == null) VideoSaverFrames.apply()
            val p = player ?: open()?.also { player = it; home.player = it } ?: return@LaunchedEffect
            DiagLog.i("视频壁纸启动(${p.currentMediaItem?.mediaId} 于 ${p.currentPosition} ms, 空闲 $idle)")
            Wallpapers.dropFilmFrost()
            if (p.playbackState == Player.STATE_IDLE) p.prepare()
            // 冷启动: 准备好、渲出第一帧就停住 —— 屏幕上已经有画面(不会揭开时是一片黑 SurfaceView),
            // 但解码器不转, 不和开屏动画抢 GPU/解码器。遮罩揭开的那一刻再放它走。
            p.playWhenReady = BootVeil.revealed
            // In over the picture each time frames come: at the start, and again after a failure
            // took it down (onPlayerError).
            snapshotFlow { showing }.collect { if (it && cover.targetValue < 1f) cover.animateTo(1f, tween(1200, easing = Motion.EaseOut)) }
        } else {
            val p = player ?: return@LaunchedEffect
            if (!keepNow) {
                if (cover.value > 0f && behindAppNow && leaveOnPicture(p)) return@LaunchedEffect
                cover.snapTo(0f)
                letGo()
                return@LaunchedEffect
            }
            p.pause()
            DiagLog.i("视频壁纸停在 ${p.currentPosition} ms")
            if (cover.value > 0f) {
                val film = p.currentMediaItem?.mediaId
                val at = p.currentPosition
                // The paused film stays while Home shows it plainly, as the aerial film does: no frame
                // read as Control Center opens or its keys stop and start the film, which on Hisense
                // VIDAA_TV MTK9652 failed the decoder and left Home black (issue #1251). It gives way
                // under a frosted panel, into an app, or once no key has come for KEEP_STOPPED_MS.
                val quiet = if (standInNow && film != null) untilQuietOrLeft({ standInNow && keepNow }, { lastInputNow }) else false
                if (!keepNow) {
                    // Into an app: on its frame if one comes in time, else let go at once and the
                    // picture catches up behind it.
                    if (behindAppNow && leaveOnPicture(p)) return@LaunchedEffect
                    cover.snapTo(0f)
                    letGo()
                    return@LaunchedEffect
                }
                val frame = film?.let { frameOf(it, at, held = true) }
                if (frame != null) Wallpapers.useLiveFrame(frame.first, film, frame.second)
                if (quiet) DiagLog.i("视频壁纸静帧接替已停影片")
                cover.animateTo(0f, tween(if (frame != null) 320 else 600, easing = Motion.EaseOut))
                if (quiet) {
                    release()
                    return@LaunchedEffect
                }
            }
            delay(KEEP_STOPPED_MS)
            release()
        }
    }
    // 开屏遮罩揭开: 停滞的影片接着走(此前只渲了第一帧); 音量由上面 settled 段在遮罩真正移除后恢复。
    LaunchedEffect(BootVeil.revealed) {
        if (BootVeil.revealed) player?.let { p ->
            if (p.playWhenReady.not()) p.playWhenReady = true
        }
    }
    LaunchedEffect(keep) {
        if (!keep && !play && player != null && cover.value == 0f) letGo()
        // Home in sight again: on the screensaver's last picture, if one of these videos played there.
        if (keep && player == null) VideoSaverFrames.apply()
    }
    // 壁纸心跳巡检: 每 5s 打一条快照(位置/缓冲/轨编码/分辨率/音轨), 区分"缓冲不足"与"解码卡死"。
    // 缓冲充足却连续两轮无进展判为解码卡死: 先原地重载, 仍卡再换下一片; 位置越出片长主动回卷。
    LaunchedEffect(player) {
        var lastPos = -1L
        var stuck = 0
        var deadRounds = 0
        // 换片(REPEAT/AUTO)后位置从 0 重新数, 上一片尾的基线不能沿用: 否则差分是大负数,
        // 会被当成"停滞"误报(6.66 真机日志里 pos 2185/3026/3864/4715 那四条就是)。
        var watched = home.player?.currentMediaItem?.mediaId
        // 判本片在本机解码扛不住: 记入会话黑名单并从轮播列表移除, 避免下一轮播回再反复卡死。
        fun dropCurrentFilm(p: ExoPlayer, reason: String) {
            val id = p.currentMediaItem?.mediaId ?: return
            if (id !in home.badFilms) home.badFilms.add(id)
            // 规格看着达标却还是掉队(如 1080p 高码率): 让后台强压一档, 下次就不再是这片原样。
            FilmOptimizer.enqueue(context, id, force = true)
            DiagLog.i("视频壁纸 $reason 片 $id 移出轮播(剩 ${p.mediaItemCount - 1} 片, 已交后台强压)")
            if (p.mediaItemCount > 1) p.removeMediaItem(p.currentMediaItemIndex)
            if (p.playbackState == Player.STATE_IDLE) p.prepare()
        }
        while (true) {
            delay(5000)
            val p = player ?: return@LaunchedEffect
            val dur = p.duration
            val pos = p.currentPosition
            val buf = p.bufferedPosition
            val now = p.currentMediaItem?.mediaId
            if (now != watched) {
                watched = now
                lastPos = -1L; stuck = 0; deadRounds = 0
            }
            val alive = p.playWhenReady && p.isPlaying && !p.isLoading
            if (alive) {
                val posDelta = if (lastPos >= 0) pos - lastPos else -1
                // 位置越界: 主时钟已冲出片长, 视频轨已无新帧, 不空转, 移出本片换下一片。
                if (dur > 0 && pos > dur + 500) {
                    DiagLog.i("视频壁纸位置越界 pos=${pos} dur=${dur} 换下一片")
                    dropCurrentFilm(p, "越界")
                    stuck = 0; deadRounds = 0; lastPos = -1L
                    continue
                }
                val ahead = buf - pos
                if (lastPos >= 0 && posDelta < 100) {
                    stuck++
                    val healthy = ahead > 3000
                    DiagLog.i("视频壁纸疑似停滞 pos=${pos} 位置差分=${posDelta}ms 缓冲=$buf 领先=${ahead}ms ${if (healthy) "缓冲充足" else "缓冲不足"} ${wallpaperTrackInfo(p, home.codecTracker?.videoDecoder)}")
                    if (stuck >= 2 && healthy) {
                        deadRounds++
                        if (deadRounds == 1) {
                            DiagLog.i("视频壁纸解码卡死, 原地重载第 1 次")
                            p.seekTo(pos)
                            p.prepare()
                        } else {
                            DiagLog.i("视频壁纸解码卡死仍未恢复, 移出本片")
                            dropCurrentFilm(p, "解码卡死")
                            deadRounds = 0
                        }
                    }
                } else {
                    stuck = 0
                    if (posDelta >= 100) deadRounds = 0
                }
                lastPos = pos
            } else {
                lastPos = pos; stuck = 0; deadRounds = 0
            }
        }
    }
    DisposableEffect(Unit) { onDispose { release() } }

    AndroidView(
        modifier = Modifier.fillMaxSize().coverShape(shape?.view ?: 0f),
        factory = { ctx -> FilmSlot(ctx).also { surface = it.surface; player?.setVideoSurfaceView(it.surface) } },
        onRelease = { player?.clearVideoSurfaceView(it.surface); surface = null },
    )
}

/** Whether a film of [shape] (width over height, 0 unknown) is the screen's shape, near enough. */
private fun screenShaped(shape: Float): Boolean =
    shape <= 0f || kotlin.math.abs(shape * Wallpapers.screenH / Wallpapers.screenW - 1f) < SHAPE_SLACK

/**
 * A film's width over its height as shown, and whether it is kept on its side with the turn in the
 * file (a phone's upright video). Its view takes its shape ([view]) only when turned: the decoders'
 * own cropping (SCALE_TO_FIT_WITH_CROPPING) fills the screen right with any film stored upright, but
 * a turned one Xiaomi MiTV-MFTR0 and TCL MT5879 turned and squeezed whole into 16:9. And a view
 * larger than the screen is not the rule: TCL MT5879's snapshot of Home, shown for a second as
 * Home comes back from an app, squeezed such a film whole into the screen.
 */
private data class FilmShape(val shape: Float, val turned: Boolean) {
    val view: Float get() = if (turned) shape else 0f
}

/** The film's view in [shape] (0 the screen's), as large as covers the screen and centred, the rest off it. */
private fun Modifier.coverShape(shape: Float): Modifier = if (screenShaped(shape)) this else layout { measurable, constraints ->
    val w = constraints.maxWidth
    val h = constraints.maxHeight
    val tall = shape < w.toFloat() / h
    val cw = if (tall) w else (h * shape).toInt()
    val ch = if (tall) (w / shape).toInt() else h
    val placeable = measurable.measure(Constraints.fixed(cw, ch))
    layout(w, h) { placeable.place((w - cw) / 2, (h - ch) / 2) }
}

/**
 * How the decoder scales a film of [shape] into its view. A turned one's view takes its shape
 * (coverShape): nothing to crop, and the decoder's cropping counted its sides before the turn,
 * zooming it in three times (Xiaomi MiTV-MFTR0).
 */
private fun scalingFor(shape: FilmShape?): Int =
    if (screenShaped(shape?.view ?: 0f)) C.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING else C.VIDEO_SCALING_MODE_SCALE_TO_FIT

/** Each owner's video's shape once it has played, for this process. */
private val filmShapes = java.util.concurrent.ConcurrentHashMap<String, FilmShape>()

/** How far a film's shape may be from the screen's and still fill it as it is (1080 against 1088 lines). */
private const val SHAPE_SLACK = 0.02f

/**
 * The key frame of the owner's video [id] nearest [atMs] at [w]×[h], with its own moment, decoded
 * in the app (AerialStream.keyFrameOfFile); null where it cannot be (not MP4, not H.264 or HEVC,
 * no software decoder, a green frame).
 */
/** 选中视频轨编码/分辨率/码率 + 音频轨格式/采样率/声道/码率 + 解码器名, 对照是否走硬解、音轨是否在位、码率是否超盒子吞吐。 */
private fun wallpaperTrackInfo(p: ExoPlayer, decoderName: String?): String = runCatching {
    var vCodec = "?"; var vRes = "?"; var vBr: Int = -1
    var aMime = "?"; var aRate = -1; var aCh = -1; var aBr: Int = -1; var aSel = -1
    for (g in p.currentTracks.groups) {
        for (i in 0 until g.length) {
            if (!g.isTrackSelected(i)) continue
            val f = g.getTrackFormat(i)
            when (g.type) {
                C.TRACK_TYPE_VIDEO -> {
                    vCodec = when {
                        f.sampleMimeType?.contains("hevc") == true || f.sampleMimeType?.contains("h265") == true -> "hevc"
                        f.sampleMimeType?.contains("av1") == true -> "av1"
                        else -> "avc"
                    }
                    if (f.width > 0 && f.height > 0) vRes = "${f.width}x${f.height}"
                    vBr = f.bitrate
                }
                C.TRACK_TYPE_AUDIO -> {
                    aSel = (0 until g.length).count { g.isTrackSelected(it) }
                    aMime = when {
                        f.sampleMimeType?.contains("mp4a") == true -> "aac"
                        f.sampleMimeType?.contains("opus") == true -> "opus"
                        f.sampleMimeType?.contains("ac3") == true -> "ac3"
                        else -> f.sampleMimeType?.substringAfterLast('/') ?: "?"
                    }
                    aRate = f.sampleRate
                    aCh = f.channelCount
                    aBr = f.bitrate
                }
            }
        }
    }
    val dur = if (p.duration != C.TIME_UNSET) "${p.duration}ms" else "?"
    val dec = decoderName?.let { n ->
        val sw = n.startsWith("OMX.google.") || n.startsWith("c2.android.") || n.startsWith("c2.google.")
        (if (sw) "软解:" else "硬解:") + n
    } ?: "?"
    "codec=$vCodec $vRes br=$vBr audio=$aMime ${aRate}Hz ${aCh}ch abr=$aBr 选中=$aSel 片长=$dur dec=$dec"
}.getOrElse { "轨信息读取失败: ${it.javaClass.simpleName}" }

/** 壁纸解码器工厂: 创建解码器时记下视频轨实际选用的解码器名, 供打点区分硬解(OMX 厂牌)与软解(c2.android/OMX.google)。 */
internal class WallpaperCodecTracker(context: android.content.Context) : DefaultRenderersFactory(context) {
    @Volatile var videoDecoder: String? = null

    private val adapterFactory = object : MediaCodecAdapter.Factory {
        private val delegate = DefaultMediaCodecAdapterFactory(context)
        override fun createAdapter(config: MediaCodecAdapter.Configuration): MediaCodecAdapter {
            val name = config.codecInfo.name
            val mime = runCatching {
                config.mediaFormat?.getString(android.media.MediaFormat.KEY_MIME) ?: ""
            }.getOrDefault("")
            if (mime.startsWith("video/")) videoDecoder = name
            return delegate.createAdapter(config)
        }
    }

    override fun getCodecAdapterFactory(): MediaCodecAdapter.Factory = adapterFactory
}

/** 读本地片宽高(读不到返回 0,0); 仅在 IO 线程调用。 */
private fun filmSize(file: java.io.File): Pair<Int, Int> = runCatching {
    val retriever = android.media.MediaMetadataRetriever()
    try {
        retriever.setDataSource(file.absolutePath)
        val w = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
        val h = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
        w to h
    } finally {
        runCatching { retriever.release() }
    }
}.getOrDefault(0 to 0)

internal suspend fun keyFrameOfVideo(context: android.content.Context, id: String, atMs: Long, w: Int, h: Int): Pair<Bitmap, Long>? {
    val film = withContext(Dispatchers.IO) { ScreensaverVideos.all(context).firstOrNull { it.id == id } } ?: return null
    val started = android.os.SystemClock.elapsedRealtime()
    val frame = try {
        withTimeoutOrNull(VIDEO_KEY_FRAME_MS) { AerialStream.keyFrameOfFile(film.file, id, atMs, w, h) }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Throwable) {
        DiagLog.i("应用内视频壁纸关键帧 ${android.os.SystemClock.elapsedRealtime() - started} ms 后失败: ${e.javaClass.simpleName} ${e.message}")
        return null
    } ?: run {
        DiagLog.i("应用内视频壁纸关键帧接管耗时 $VIDEO_KEY_FRAME_MS ms")
        return null
    }
    DiagLog.i("应用内视频壁纸关键帧解码耗时 ${android.os.SystemClock.elapsedRealtime() - started} ms (${frame.codec} ${frame.decodeMs} ms, 偏移 ${frame.timeMs - atMs} ms)")
    // Green as a lost colour plane reads (see LiveWallpaper's keyFrameDecodedInApp); a dark frame
    // of a night film is the film's own.
    if (unreadable(frame.bitmap) == "green") {
        DiagLog.i("视频壁纸解码帧为绿屏; 弃用")
        return null
    }
    return frame.bitmap to frame.timeMs
}

/** The longest a key frame of the owner's video may take to decode in the app (a 4K HEVC one on a slow TV): then the next way. */
private const val VIDEO_KEY_FRAME_MS = 4_000L

/** Frame [atMs] of the owner's video [id], screen-sized and drawable on, or null. */
private fun fileFrame(context: android.content.Context, id: String, atMs: Long, w: Int, h: Int): Bitmap? {
    val film = ScreensaverVideos.all(context).firstOrNull { it.id == id } ?: return null
    val mmr = MediaMetadataRetriever()
    retrieving = true
    return try {
        mmr.setDataSource(film.file.path)
        val frame = mmr.getFrameAtTime(atMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST) ?: return null
        app.orchard.tv.wallpaper.Images.cover(frame, w, h).let {
            if (it.isMutable && it.config == Bitmap.Config.ARGB_8888) it else it.copy(Bitmap.Config.ARGB_8888, true)
        }
    } catch (e: Exception) {
        DiagLog.i("视频壁纸帧未解码: ${e.javaClass.simpleName}")
        null
    } finally {
        runCatching { mmr.release() }
        retrieving = false
    }
}

/** Whether [fileFrame] is reading a frame through the media server's retriever. */
@Volatile private var retrieving = false

private const val RETRIEVER_WAIT_MS = 3_000L

/** How long the film waits for the picture catching up behind an app (letGo) before it goes on anyway. */
private const val CATCH_UP_WAIT_MS = 1_500L

/** The picture's spot is near enough where the film was let go: no catching up. */
private const val SAME_SPOT_MS = 1_500L
