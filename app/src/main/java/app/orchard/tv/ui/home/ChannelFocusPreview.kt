package app.orchard.tv.ui.home

import android.net.Uri
import android.view.SurfaceView
import android.view.TextureView
import android.widget.FrameLayout
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.ui.AspectRatioFrameLayout
import app.orchard.tv.ui.components.GlassToast
import app.orchard.tv.ui.components.liquidGlass
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import android.media.MediaCodecList
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.DefaultMediaCodecAdapterFactory
import app.orchard.tv.LiveSource
import app.orchard.tv.R
import app.orchard.tv.apps.LiveStreamShare
import app.orchard.tv.apps.BiliAccount
import app.orchard.tv.ui.BootVeil
import app.orchard.tv.settings.AerialSettings
import app.orchard.tv.apps.BiliLiveApi
import app.orchard.tv.apps.LiveQualityOptions
import app.orchard.tv.system.DiagLog
import app.orchard.tv.system.DeviceClass
import app.orchard.tv.system.NetKind
import app.orchard.tv.system.SystemProbe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.awaitAll
import org.json.JSONObject

@Composable
fun ChannelFocusPreview(
    source: LiveSource?,
    modifier: Modifier = Modifier,
    /**
     * 冷启动首屏是否已稳定: 首起播等它放开再建播放器, 避免和壁纸影片同时冷启动抢解码器。
     * 必须是读取函数而不是 Boolean: 传值的话起播协程在开始那一刻就把 false 闭包进去了,
     * snapshotFlow 读的是常量、永远不会再发, 首起播就永远停在这个等待里(实测热启动必现:
     * 只打 "wait bootStable", 之后再无取流/READY/超时日志, 加载卡片一直挂着)。
     */
    gateOpen: () -> Boolean = { true },
    onFallback: () -> String? = { null },
    onRevert: (String) -> String? = { null },
    onReadyChange: (Boolean) -> Unit = {},
    onStatusRefresh: () -> Unit = {},
    onRevertFail: () -> Unit = {},
    onSwitched: (String) -> Unit = {},
    onActuallyPlayingChange: (Boolean) -> Unit = {},
    // 加载中(含切源): 由 HomeScreen 画在最上层, 盖住壁纸和预览影片
    onLoadingChange: (Boolean) -> Unit = {},
    /** 切到指定源(和菜单里点选同一套: 先挂起, 新流真开播才提交)。 */
    onPickSource: (String) -> Unit = {},
    /** 当前全部直播源(带 liveStatus: 1 开播 / 2 下播 / 0 未知)。 */
    sourcesNow: () -> List<LiveSource> = { emptyList() },
    /** 所有直播源都下播时: 把焦点移出直播卡片, 落到相邻的普通卡片上。 */
    onMoveOffLiveCard: () -> Unit = {},
    /** 全局玻璃胶囊提示: 预览被销毁后还要看的提示走这个(焦点一移出直播卡, 预览就 dispose 了)。 */
    onGlobalToast: (String) -> Unit = {},
    /** 全灭待机壁纸态翻转通知: 待机=true(预览位退回壁纸), 唤醒=false(又在播直播)。 */
    onIdleChange: (Boolean) -> Unit = {},
    /** 画质等偏好变更后自增的重载信号; 变化时即使源没变也重新取流。 */
    externalReload: Int = 0,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var player by remember { mutableStateOf<ExoPlayer?>(null) }
    // 可观察的前台暂停镜像: st.paused 是 @Volatile 不驱动重组, 这里镜像一份 mutableStateOf 供弹幕
    // active 闸门读取并触发连接 effect 重启; ON_PAUSE/ON_RESUME/ON_STOP/ON_START 同步翻转。
    var pausedUi by remember { mutableStateOf(false) }
    // 累计下载字节(DataSource 包装统计), 用于心跳快照估算实际吞吐码率, 对照 BT 同房档位。
    val loadBytes = java.util.concurrent.atomic.AtomicLong(0)
    // 渲染视图: SurfaceView(默认, 硬件直出更锐) 或 TextureView(兜底回退)。类型用 Any? 容纳两种。
    var renderView by remember { mutableStateOf<Any?>(null) }
    // 垫图: 垫在视频层下方, 供 contain 留边与首帧前垫底。
    // 归属严格跟着"当前画面所属的源"(posterId)走 —— 切源时先不换, 新流首帧渲染完才换,
    // 否则用户还看着旧源, 留边却露着新源的图标, 观感很怪。
    var blurFrame by remember { mutableStateOf<ImageBitmap?>(null) }
    var posterId by remember { mutableStateOf<String?>(null) }
    // 新源模糊垫片预解码缓冲: 间隙提前解码垫底, 首帧后再提交给 blurFrame; 回退旧源不提交, 不露新台图标。
    var pendingPoster by remember { mutableStateOf<ImageBitmap?>(null) }
    var pendingPosterId by remember { mutableStateOf<String?>(null) }
    // 当前视频宽高比(宽/高), 0 表示尺寸未知; 视频层按它在容器内 contain 居中, 不把画面拽满整个 surface。
    var videoAspect by remember { mutableStateOf(0f) }
    // 新流尺寸先挂起, 等首帧渲染后再应用: 切到不同比例的源时, 旧末帧不会被按新比例拉伸一下。
    var pendingAspect by remember { mutableStateOf(0f) }
    // 本次播放是否已经渲染出首帧(切源时重置)。
    var frameShown by remember { mutableStateOf(false) }
    // 切源间隙临时走 TextureView: 新建 TV 空纹理透明, 透出下层壁纸, 避免 SurfaceView
    // 独立层在旧帧释放到新首帧之间空窗填黑; 间隙垫图层一并隐藏, 旧台垫图不跳帧。
    // 新流首帧出画后翻回 SurfaceView 直出。
    var transientTexture by remember { mutableStateOf(false) }

    var restartSignal by remember { mutableStateOf(0) }
    // 硬解运行时解码失败(4003)后置真: 重建 player 时只挑软解(c2.android/OMX.google), 降一次软解兜底。
    val forceSoftware = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    // 一次性: 4003 降软解重启 effect 时, 绕过"已在当前源"的跳过分支, 强制重建 player。
    val pendingSoftwareRebuild = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    // 解码器资源被回收(4006)后释放旧实例重建一次; 重建后仍 4006 不再重 build, 落到换源兜底。
    val reclaimRebuild = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    // 每次真正离开前台(ON_STOP)自增: 正在取流/加载的那条协程跟着取消, 免得在后台悄悄起播。
    var stopTick by remember { mutableStateOf(0) }
    // 上一次消费的画质重载信号; 信号变化时旧流地址缓存是别的档位, 要清掉重新解析
    var lastReload by remember { mutableStateOf(externalReload) }
    // 看门狗自动切走时, 不弹"已经从X切换至Y", 只留"卡顿严重"那条
    var suppressSwitchToast by remember { mutableStateOf(false) }
    // 状态聚合：disposed/paused 是纯守卫旗标(不驱动重组, @Volatile), loading/toastMessage 是 UI 状态
    val st = remember { PreviewState() }
    // 切源黑幕: 盖在播放器之上、加载图之下的一张全屏黑。
    // 原来的过渡靠"切源间隙临时翻 TextureView 留住旧末帧", 但旧帧绑的是旧表面, 松手那一刻仍有一段
    // 黑/透壁纸的窗口(#896 三段空窗), 而且保 SV 锐度和消空窗本来就打架。改成一整块不透明的白:
    // 换源前快速推到全白, 新首帧落地后再淡回去 —— 中间那段无论黑屏、双层还是壁纸, 用户都看不到。
    // 加载指示已从整屏烤图改为顶部条最右的加载胶囊(HomeScreen/DmControlBar), 不在本组件层内。
    // 用 Animatable 而不是 animateFloatAsState: "准备切换"那一刻要先把幕推到全黑再动表面,
    // 这个 await 只有 Animatable 给得了。换成状态驱动就没法保证切换瞬间一定不透明。
    val veil = remember { androidx.compose.animation.core.Animatable(0f) }
    // 切源过渡幕复用开屏那套静态视觉: 渐变背景 + 品牌图标 + 字 + 底部"直播正在准备中"。
    // 烤图只做一次(remember 住), 切换时零解码、零滞后; 烤不出来就回退纯黑幕。
    val splashBmp = remember(context) {
        runCatching { app.orchard.tv.ui.bakeSplashBitmap(context, "直播正在准备中") }.getOrNull()
    }
    val splashFrame = remember(splashBmp) { splashBmp?.asImageBitmap() }
    // 幕布底图优先取新源房间封面(轮询阶段已预热落盘); 没有再退回开屏烤图, 最后黑幕。
    // 封面按当前源 id 归属, 不会露出上一路的封面。仅在"直播封面"过渡模式下解码, 默认模式不解封面。
    val coverFrame = remember(source?.id, AerialSettings.effectiveTransitionMode) {
        if (AerialSettings.effectiveTransitionMode == AerialSettings.TransitionMode.Cover) {
            source?.id?.let { sid ->
                runCatching { app.orchard.tv.apps.LiveAvatar.coverFile(context, sid) }.getOrNull()
                    ?.takeIf { it.exists() }
                    ?.let { runCatching { BitmapFactory.decodeFile(it.path) }.getOrNull()?.asImageBitmap() }
            }
        } else null
    }
    // 淡入 / 淡出同长(240ms): 进出对称, 避免盖幕突兀、落幕又偏缓。
    val veilInMs = 240
    val veilOutMs = 240
    // 首帧到"垫图换稳"之间留的余量: 白幕先按住这么久再开始淡出, 否则淡出前段会露出
    // 上一路的模糊图标(垫图是 posterId 变了之后才异步解码 + 模糊出来的, 不是同帧到位)。
    val veilHoldMs = 100L
    // Animatable.animateTo 要靠 withFrameNanos 推进, 必须在带 MonotonicFrameClock 的上下文里跑。
    // 下面那个 scope 是手搓的 CoroutineScope(Dispatchers.Main), 没有 clock —— 6.7 拿它去淡出,
    // 首帧回调里直接抛 "A MonotonicFrameClock is not available", 主线程崩掉, 桌面闪退。
    // rememberCoroutineScope 继承的是 composition 的上下文, 自带 clock, 用它跑这两个动画。
    val veilScope = androidx.compose.runtime.rememberCoroutineScope()
    // 淡出只允许发起一次: setLoading(false) 的兜底和 onRenderedFirstFrame 都会来退白幕,
    // 两条各自 launch 会互相取消(Animatable 的 mutatorMutex), 后到的那个会抢在"等垫图"之前
    // 直接开淡出, 于是又露出上一路的模糊图标。这里用一个一次性闸门串起来。
    val veilDismissStarted = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    // 白幕卡死兜底: 万一一直不出帧, 2.5s 后也要把白幕落下去, 不能永远一屏白。
    var veilForceJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    // holdMs: 先让白幕再按这么久再开始淡出(等垫图换稳); 0 表示立刻淡出。
    fun dismissVeil(holdMs: Long) {
        // 没出首帧就不许退白幕 —— 这是"淡出还看得见上一路模糊图"的真正原因:
        // setLoading(false) 的兜底会比首帧早几百毫秒来(实测 -312ms), 那会儿画面上还是旧帧/垫图,
        // 白幕一退就是旧台图标。这里把退白幕的权利收归到"首帧已到"之后。
        if (!frameShown) {
            if (veilForceJob == null) {
                DiagLog.i("直播预览: 白幕暂不退 未出帧 hold=${holdMs}ms")
                veilForceJob = veilScope.launch {
                    kotlinx.coroutines.delay(2500)
                    DiagLog.i("直播预览: 白幕强制落 2.5s 未出帧 alpha=${"%.2f".format(veil.value)}")
                    veilDismissStarted.set(true)
                    veil.snapTo(0f)
                    veilForceJob = null
                }
            }
            return
        }
        veilForceJob?.cancel(); veilForceJob = null
        if (!veilDismissStarted.compareAndSet(false, true)) return
        veilScope.launch {
            if (holdMs > 0L) kotlinx.coroutines.delay(holdMs)
            DiagLog.i("直播预览: 白幕退 hold=${holdMs}ms 退前alpha=${"%.2f".format(veil.value)} 垫图=${if (blurFrame != null) "有" else "无"}")
            runCatching { veil.animateTo(0f, tween(veilOutMs)) }.onFailure { veil.snapTo(0f) }
        }
    }
    // toast 时序：每次 showToast 都自增, 即使文案相同也重置 4s 倒计时
    var toastTick by remember { mutableStateOf(0) }
    fun showToast(msg: String) {
        st.toastMessage = msg
        toastTick++
    }

    // 候选流缓存: 每个源对应一组有序候选(同 codec 的备用 CDN host 在前, 其它 codec 在后),
    // 原地重载时依次轮换, 不再每次卡住都新建播放器、重拉整条流。
    val streamCache = remember { mutableMapOf<String, StreamCandidates>() }
    val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main + kotlinx.coroutines.SupervisorJob())

    // 加载该路的垫图: 先确保图标模糊底图存在, 再按渲染视图挑图源。
    // TextureView 能抓帧, 优先用该路的真实画面快照; 没抓过就退回图标模糊图。
    // SurfaceView 是独立硬件层, 应用侧取不到位图, 只能用图标模糊图。
    // 关键: 真实画面快照必须做模糊(Images.frost)才能当垫图 —— 垫图是按 cover 裁铺整屏的,
    // 竖屏源在横屏容器里 contain 只占中间一条, 左右露出的就是这张铺满图; 不模糊就是两侧
    // 清清楚楚的放大画面, 看着像同一帧被并排拼了三份。
    // 解码 + 模糊都在 IO 线程: frost 要缩图并跑三遍 boxBlur, 放主线程会卡一下。
    suspend fun decodePoster(id: String): android.graphics.Bitmap? {
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { app.orchard.tv.apps.LiveAvatar.ensureBlur(context, id) }
                .onFailure { DiagLog.i("直播预览: 垫图 ensureBlur 异常 id=$id 原因=${it.message}") }
            runCatching {
                // 垫片图优先级对齐手机端 H5: 实时抓帧 > 房间封面 > 主播头像/图标模糊。
                // 浅色系头像直接做衬底会显发白, 房间封面是横版海报, 铺满留边更贴合观感。
                val snapshot = if (AerialSettings.surfaceViewRender) null
                else app.orchard.tv.apps.LiveAvatar.frameFile(context, id).takeIf { it.exists() }
                val cover = app.orchard.tv.apps.LiveAvatar.coverFile(context, id).takeIf { it.exists() }
                val file = snapshot ?: cover ?: app.orchard.tv.apps.LiveAvatar.blurFile(context, id)
                val src = when { snapshot != null -> "快照"; cover != null -> "封面"; else -> "图标图" }
                if (!file.exists()) {
                    DiagLog.i("直播预览: 垫图文件不存在 id=$id 来源=$src")
                    return@runCatching null
                }
                val bmp = android.graphics.BitmapFactory.decodeFile(file.path)
                if (bmp == null) {
                    DiagLog.i("直播预览: 垫图解码为空 id=$id 来源=$src 大小=${file.length()}B")
                    return@runCatching null
                }
                DiagLog.i("直播预览: 垫图 id=$id 来源=$src 尺寸=${bmp.width}x${bmp.height}")
                // 头像模糊图本身已经是软的; 抓帧/封面必须 frost 一次才当衬底。
                if (snapshot != null || cover != null) app.orchard.tv.wallpaper.Images.frost(bmp) else bmp
            }.getOrNull()
        }
    }

    fun loadPoster(id: String) {
        scope.launch {
            val soft = decodePoster(id) ?: return@launch
            if (st.disposed) return@launch
            blurFrame = soft.asImageBitmap()
        }
    }

    // 间隙提前解码新源垫片到 pendingPoster: 不直接盖当前 blurFrame, 首帧后提交,
    // 避免回退旧源时下垫图露成新台图标。
    fun preloadPoster(id: String) {
        scope.launch {
            val soft = decodePoster(id) ?: return@launch
            if (st.disposed) return@launch
            pendingPoster = soft.asImageBitmap()
            pendingPosterId = id
        }
    }

    // 选中视频轨编码/码率/分辨率打点: 区分直播走 AVC 还是 HEVC、轨码率与原生尺寸, 复测"同 1080p 仍偏柔"是否编码/码率落差。
    fun logTrackCodecs(p: ExoPlayer?) {
        p ?: return
        runCatching {
            val tracks = p.currentTracks
            for (g in tracks.groups) for (i in 0 until g.length) {
                if (!g.isTrackSelected(i)) continue
                val f = g.getTrackFormat(i)
                val mime = f.sampleMimeType ?: ""
                if (!mime.startsWith("video/")) continue
                val codec = when {
                    mime.contains("hevc") || mime.contains("h265") -> "hevc"
                    mime.contains("av1") -> "av1"
                    else -> "avc"
                }
                // 色彩信息优先取解码器当前视频格式(容器/FLV 常不在轨声明里带色彩元数据,
                // 轨格式读出来是 -1); videoFormat 由解码器协商后填充, 更接近实际输出。
                val vf = p.videoFormat
                val ci = vf?.colorInfo?.takeIf { it.colorSpace != -1 } ?: f.colorInfo
                DiagLog.i("直播预览: 视频轨 id=${source?.id} 编码=$codec mime=$mime codecs=${f.codecs ?: "-"} 码率=${f.bitrate} 尺寸=${f.width}x${f.height} 色域=${ci?.colorSpace ?: -1} 传输=${ci?.colorTransfer ?: -1} 范围=${ci?.colorRange ?: -1}")
            }
        }
    }

    // 设备可用解码器清单: google/c2.android 为软解候选, 其余厂牌名(如 OMX.amlogic.*)为硬解; 复测直播是否回退软解。
    fun logDeviceDecoders() {
        runCatching {
            val ml = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            fun names(mime: String) = ml.codecInfos.filter { !it.isEncoder && it.supportedTypes.contains(mime) }.map { it.name }
            DiagLog.i("直播预览: 设备解码 avc=[${names(MimeTypes.VIDEO_H264).joinToString(",")}] hevc=[${names(MimeTypes.VIDEO_H265).joinToString(",")}]")
        }
    }

    var retryCount by remember { mutableStateOf(0) }
    // 原地重载进行中: 看门狗和播放器错误回调可能同时进来, 防重入
    val reloadBusy = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    // 断网等待中: 网络不可达时不反复重试/切源, 只留一个等待网络恢复的协程
    val netWaitBusy = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    // 恢复中: 客户端的"转圈"状态。全程挂直播加载图, 期间播放器报错不弹失败提示
    val recovering = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    // 看门狗"疑似卡住"遮罩是否被持有: 缓冲事件收图时不能把看门狗刚挂上的遮罩提前收掉
    val suspectHeld = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    // 一次恢复只提示一条"正在重新获取地址", 真出画面后复位, 下次卡住才再提示
    val hintShown = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    // 播放器报错计数: 重载循环靠它立刻判定这一路起不来, 不必等满 8 秒
    var errorTick by remember { mutableStateOf(0) }
    // 最近一次播放器错误是否为坏 HTTP 状态(403/404 等): 同批候选共用签名/节点, 单路被拒多半
    // 整批失效, 这种不需要轮完两路才重取 playinfo, 第一路就该清缓存拿新签名。
    var lastErrorIsBadHttp by remember { mutableStateOf(false) }
    // 恢复中"网络已断开"提示只弹一次, 免得每秒刷新
    val netHint = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    // 原地重载连续未成功的次数: 退避重试的指数间隔按它算, 真出画面才清零
    val recoverAttempt = remember { java.util.concurrent.atomic.AtomicInteger(0) }
    // 心跳兜底的跨轮快照: 位置/渲染帧计数, 以及连续无进展的 tick 数
    var hbLastPos by remember { mutableStateOf(-1L) }
    var hbLastRendered by remember { mutableStateOf(-1L) }
    var hbLastBuf by remember { mutableStateOf(-1L) }
    var hbLastBytes by remember { mutableStateOf(-1L) }
    var hbLastBytesAt by remember { mutableStateOf(0L) }
    var hbDeadTicks by remember { mutableStateOf(0) }
    // 心跳连续零出帧 tick 数: 位置半速假走骗过位置口径时, 用渲染帧独立兜底。
    var hbNoFrameTicks by remember { mutableStateOf(0) }
    // 最近一次首帧回调的时刻: 与解码器渲染计数交叉验证"真出帧", 防止旧 player 计数残留导致增量判据失效。
    var lastFirstFrameAt by remember { mutableStateOf(0L) }
    // 最近一次把 player 绑到可见 surface 的时刻: 与首帧时刻相减量化切源黑段(表面清空到新画面落地)。
    var bindSurfaceAt by remember { mutableStateOf(0L) }
    // 首起播连续未就绪次数: 超过一路就清掉旧候选缓存, 下一轮重拉 playinfo 拿新签名/新节点。
    var firstRunBadAttempts by remember { mutableStateOf(0) }
    // 当前在播这一路流地址的签名到期时间(秒级 epoch); -1 表示无签名(普通 m3u8/直链), 不按到期判。
    var currentExpiresAt by remember { mutableStateOf(-1L) }
    // 签名主动续签进行中: 与 reloadBusy 类似防重入, 心跳/看门狗不会同时进来抢同一个 player。
    val renewBusy = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    // 短窗口频繁 rebuffer 换线: 最近几次进缓冲的时刻戳, 用于判定短时间内反复卡缓冲。
    val rebufferTimes = remember { mutableListOf<Long>() }
    // 短窗口换线防重入: 一次换节点进行中不再叠加第二次。
    val rebufferSwitchBusy = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    // 当前已在播放的源名称(用于切换失败时提示继续观看谁)
    var currentPlayingName by remember { mutableStateOf<String?>(null) }
    // 上一个正在播放的源 id(切换失败时回退焦点)
    var playingSourceId by remember { mutableStateOf<String?>(null) }
    // 本轮自动转移已试过、起不来的源: 就近顺延选源时排除, 避免在已死候选上反复打转;
    // 新流真正出帧后清空(新一轮观看重新计数)。
    val triedIds = remember { mutableStateOf<Set<String>>(emptySet()) }
    // 全灭待机壁纸态: 所有可选直播源都下播/起不来时, 预览位退回壁纸, 焦点仍留在直播卡上;
    // 轮询到开播源后就近唤醒切过去。待机期间不起流、不挂遮罩。
    var idleWallpaper by remember { mutableStateOf(false) }

    /**
     * 统一切换直播加载遮罩("直播正在加载中"卡片)并记诊断日志。
     * 所有 st.loading 赋值都走这里: 每次翻转记下原因与当时上下文(播放状态/缓冲/就绪/忙态/嫌疑持有),
     * 下次复现可直接定位是哪条路径挂上、又是哪道守卫把撤销挡掉; 状态没变化不重复打点。
     */
    fun setLoading(on: Boolean, reason: String) {
        if (st.loading == on) return
        st.loading = on
        // 任何一条撤下遮罩的路径都把白幕一起收掉: 遮罩和白幕是同一次过渡的两半,
        // 漏关会留一整屏白, 比原来的黑屏更难看。
        if (!on) dismissVeil(veilHoldMs)
        val p = player
        DiagLog.i(
            "直播预览: 遮罩${if (on) "挂上" else "撤下"} id=${source?.id ?: playingSourceId} 原因=$reason " +
                "state=${if (p != null) playerStateName(p.playbackState) else "无播放器"} " +
                "isLoading=${p?.isLoading ?: "-"} ready=${st.ready} 播放器=${if (p != null) "已绑定" else "无"} " +
                "suspect=${suspectHeld.get()} reloadBusy=${reloadBusy.get()} recovering=${recovering.get()}"
        )
    }
    // 把加载状态报给外面: 加载图要画在壁纸/预览影片之上
    LaunchedEffect(st) {
        androidx.compose.runtime.snapshotFlow { st.loading }.collect { onLoadingChange(it) }
    }
    // 加载遮罩：直接显示/隐藏，不用alpha渐变动画(低端GPU fill rate优化)
    val loadingAlpha by androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (st.loading) 1f else 0f,
        animationSpec = androidx.compose.animation.core.tween(if (st.loading) 100 else 250),
        label = "loadingAlpha"
    )
    // 当前正在跑的卡顿看门狗(纯运行时对象, 不驱动重组; 换源/dispose时 stop)
    val watchdogRef = remember { mutableStateOf<PlaybackWatchdog?>(null) }
    // 当前 player 挂载的 listener 引用(纯运行时; release 前必须 removeListener,
    // 否则 release 旧 player 会触发旧 listener 的 onPlayerError, 旧闭包还拿着旧 source 上下文,
    // 会误调 onFallback/onRevert)
    val playerListenerRef = remember { mutableStateOf<Player.Listener?>(null) }
    // 缓冲超时兜底任务: 就绪后掉缓冲时挂起, 超时仍无进展走统一救场; 回 READY/出帧/重载/dispose 即取消
    var stallWatchJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    // 缓冲遮罩短延迟确认任务: 进缓冲不立刻挂图, 延迟一小段仍在缓冲才上加载图, 避开切片拉取抖动闪图
    var veilDelayJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }

    // ===== 卡住时的统一救场 =====
    // 规矩是"先查开播/下播, 再决定怎么动":
    //  - 还在开播: 重新加载本场。看门狗开着时, 30 秒内救场超过 3 次(第 4 次)才升级成换源;
    //  - 本场下播: 换到央视网快看;
    //  - 央视网快看也下播: 换到最近一个开播的源;
    //  - 一个开播的都没有: 焦点移出直播卡片, 去看壁纸。
    // 每个动作配一条磨砂提示(4 秒自动消失); 换源/重载都会走 st.loading, 加载图照常盖满全屏。
    val recoverTimes = remember { mutableListOf<Long>() }
    // 重组会重建这个局部变量, 用原子量把它钉在 remember 里, 免得两次救场撞在一起
    val stallBusy = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    fun noteRecover(): Int {
        val now = android.os.SystemClock.elapsedRealtime()
        recoverTimes.removeAll { now - it > STALL_WINDOW_MS }
        recoverTimes += now
        return recoverTimes.size
    }

    /**
     * 失败原因归类与文案(判定顺序固定: 网络 → 下播 → 空地址 → 地址失效/播放失败)。
     * 顺序很重要: 网络断的时候解析/播放同样会失败, 必须先判网络, 否则会把断网说成地址失效。
     *
     * @param offline 调用方已查过的下播结果(仅 B 站可判; 非 B 站传 false)
     * @param hasOld  是否还有旧源在播(有旧则回退旧源, 文案带"请继续观看")
     * @param fallbackLabel 无旧源时切过去的备用源名
     * @param oldLabel 有旧源时仍在看的旧源名
     */
    fun failureToast(
        offline: Boolean,
        hasOld: Boolean,
        fallbackLabel: String? = null,
        oldLabel: String? = null,
        decodeFail: Boolean = false,
        httpRejected: Boolean = false,
    ): String {
        val sourceName = source?.name ?: "该源"
        // 这里是拼文案, 不做连通性探测(探测会阻塞几百毫秒), 只看系统的 VALIDATED 位
        val netOffline = !SystemProbe.online(context, probe = false)
        val urlEmpty = source?.url?.trim().isNullOrEmpty()
        val keepWatching = oldLabel ?: "上一个源"
        val netMsg = if (hasOld) "网络未连接，「$sourceName」暂时无法观看，请继续观看「$keepWatching」" else "网络未连接，「$sourceName」暂时无法观看"
        val offMsg = if (hasOld) "「$sourceName」已下播，请继续观看「$keepWatching」" else "「$sourceName」已下播，请观看「${fallbackLabel ?: "备用源"}」"
        // 解码失败不是地址问题: 源还在开播, 只是这台机器解不出画面, 不能说"地址可能失效"
        val decMsg = if (hasOld) "「$sourceName」的画面暂时无法解码，请继续观看「$keepWatching」" else "「$sourceName」的画面暂时无法解码，请观看「${fallbackLabel ?: "备用源"}」"
        // 403/节点拒绝: 源仍在开播, 只是这一节点/码率当前被拒, 不等于地址失效; 换线路/换源即可恢复。
        val rejMsg = if (hasOld) "「$sourceName」暂时无法播放，已切换线路，请继续观看「$keepWatching」" else "「$sourceName」暂时无法播放，请观看「${fallbackLabel ?: "备用源"}」"
        val badMsg = if (hasOld) "「$sourceName」的直播地址可能失效了，请继续观看「$keepWatching」" else "「$sourceName」的直播地址可能失效了，请检查"
        return when {
            netOffline -> netMsg
            offline -> offMsg
            urlEmpty -> "「$sourceName」暂未设置直播地址"
            decodeFail -> decMsg
            httpRejected -> rejMsg
            else -> badMsg
        }
    }

    /** 旧源(切换前本来在播的那一路)是否已被后台轮询确认下播(liveStatus==2)。 */
    fun oldSourceOffline(): Boolean {
        val oldId = playingSourceId ?: return false
        return sourcesNow().firstOrNull { it.id == oldId }?.liveStatus == 2
    }

    /** 离 [origin] 最近的开播源(排除 [exclude]); liveStatus==1 才算开播。 */
    fun nearestLive(exclude: Set<String>): LiveSource? {
        val list = sourcesNow()
        val origin = list.indexOfFirst { it.id == source?.id }.let { if (it < 0) 0 else it }
        return list.withIndex()
            .filter { (_, s) -> s.id !in exclude && s.liveStatus == 1 }
            .minByOrNull { (i, _) -> kotlin.math.abs(i - origin) }
            ?.value
    }

    /** 全灭待机: 释放直播播放器、把预览位退回壁纸; 焦点仍留在直播卡, 等轮询到开播源自动唤醒。 */
    fun enterIdleWallpaper() {
        player?.release(); player = null
        // 待机后旧看门狗/累计兜底若继续跑, 会拿着残留的旧源 id 对已释放的播放器判 frozen,
        // 又把加载遮罩挂回来并触发原地重载( kids 切走当前源时复现): 这里一并停掉, 不再判死。
        watchdogRef.value?.stop()
        stallWatchJob?.cancel(); stallWatchJob = null
        veilDelayJob?.cancel(); veilDelayJob = null
        st.ready = false
        st.loading = false
        // 就绪态同步给外层: 否则 liveReadyState 残留 true, 壁纸影片被"直播已出帧"条件冻住,
        // 待机态视频壁纸停在一帧不动(问题2)。
        onReadyChange(false)
        // 清掉旧源的模糊垫图: 待机要透出下层壁纸, 垫图若留在屏幕上会把壁纸整片盖住(问题1)。
        // 唤醒起流前由 source 变更 effect 重新铺新源垫图, 不会留边露旧台图标。
        blurFrame = null
        posterId = null
        pendingPoster = null; pendingPosterId = null
        if (!idleWallpaper) {
            idleWallpaper = true
            onIdleChange(true)
        }
        onGlobalToast("所有直播卡片均已下播，请欣赏壁纸")
    }

    /**
     * 起流失败后的就近顺延: 确属下播([offline])时, 在本轮已试过的候选之外挑最近的开播源切过去;
     * 挑不到说明所有可选直播源都已下播/起不来, 进入全灭待机壁纸态(焦点仍留在直播卡, 等开播
     * 自动唤醒), 不再移到普通应用卡或回桌面。非下播(网络抖动/解码失败)仍走原有备用源兜底。
     *
     * @param failedId 本轮起不来的源 id(记入排除集, 避免回头再试)
     * @param offline 是否已查明下播
     * @return 切过去的新源名(供提示文案); 待机返回 null, 非下播返回备用源名
     */
    fun pickNextLiveOrLeave(failedId: String?, offline: Boolean): String? {
        if (offline) {
            val next = nearestLive(exclude = triedIds.value + setOfNotNull(failedId))
            if (next != null) {
                if (failedId != null) triedIds.value = triedIds.value + failedId
                onPickSource(next.id)
                return next.name
            }
            enterIdleWallpaper()
            return null
        }
        return onFallback()
    }

    /** 待机唤醒: 退出待机态、清空本轮死候选, 就近切到刚开播的源。 */
    fun wakeFromIdle(next: LiveSource) {
        triedIds.value = emptySet()
        onPickSource(next.id)
        idleWallpaper = false
        onIdleChange(false)
    }

    /**
     * 原地重载(对齐 B 站客户端的缓冲重载): 不销毁 player、不解绑 surface, 只换 MediaSource。
     * TextureView 保留最后一帧, 新流缓冲上来自动续播; 候选里还有备用 CDN/编码就先轮换,
     * 全部耗尽才重新调 playinfo 取新签名地址。
     */
    // 重载失败后交回救场流程的入口: 两个局部函数互相引用, 用变量打破前向引用限制
    var retryStall: (String) -> Unit = {}
    // handleStall 定义在 startWatchdog 之后, 用变量打破前向引用限制
    var onJankHandler: (String) -> Unit = {}

    fun cancelStallWatch() {
        stallWatchJob?.cancel()
        stallWatchJob = null
    }

    fun cancelVeilDelay() {
        veilDelayJob?.cancel()
        veilDelayJob = null
    }

    /**
     * 跨横跳卡死累计兜底: 起流/恢复成功后挂一个独立轮询, 持续看播放器有没有实质进展。
     * 与看门狗、心跳互补 —— 关键区别是不被 BUFFERING/READY 横跳里的间歇 READY 打断:
     * 回 READY 但位置/缓冲/出帧没实质推进, 不清零累计; 只有真推进才清零。累计无进展
     * 达到 [STALL_TOTAL_MS] 即走统一救场(重载/换源), 避免反复卡顿一分钟后冻在最后一帧。
     */
    fun armStallWatch() {
        cancelStallWatch()
        // 未就绪/恢复中/重载中/离台前不挂: 这段交给起流超时与重载循环, 避免抢流程。
        if (st.disposed || st.paused || recovering.get() || reloadBusy.get() || !st.ready) return
        val sid = playingSourceId ?: source?.id ?: return
        val p = player ?: return
        var lastPos = p.currentPosition
        var lastBuf = p.bufferedPosition
        var lastRendered = try {
            (p.videoDecoderCounters?.also { it.ensureUpdated() }?.renderedOutputBufferCount ?: 0L).toLong()
        } catch (t: Throwable) { 0L }
        var accumMs = 0L
        stallWatchJob = scope.launch {
            while (true) {
                kotlinx.coroutines.delay(STALL_POLL_MS)
                if (st.disposed) return@launch
                // paused/recovering/reloadBusy 是临时态: 不能像以前那样直接退出协程,
                // 否则忙态一过这条累计兜底就永久丢失; 本轮跳过, 下一轮继续盯。
                if (st.paused || recovering.get() || reloadBusy.get()) continue
                if (playingSourceId != sid) return@launch
                val pc = player ?: return@launch
                val pos = pc.currentPosition
                val buf = pc.bufferedPosition
                val rendered = try {
                    (pc.videoDecoderCounters?.also { it.ensureUpdated() }?.renderedOutputBufferCount ?: 0L).toLong()
                } catch (t: Throwable) { 0L }
                val posDelta = pos - lastPos
                val bufDelta = buf - lastBuf
                val rendDelta = rendered - lastRendered
                lastPos = pos; lastBuf = buf; lastRendered = rendered
                // 实质进展认位置推进或解码器出帧: 横跳流回 READY 时常吐一帧残留/关键帧, 位置并没走;
                // 缓冲拉到新切片也不代表画面在播, 都不能清零卡死累计 —— 否则间歇缓冲微涨会把
                // 12s 累计反复打断, 永远凑不满。位置在挂住时会半速假走, 单看位置会被骗过。
                val alive = posDelta >= HEARTBEAT_POS_MIN_MS || rendDelta > 0L
                if (alive) { accumMs = 0L; continue }
                accumMs += STALL_POLL_MS
                if (accumMs >= STALL_TOTAL_MS) {
                    DiagLog.i("直播预览: 跨横跳累计无进展 ${accumMs}ms id=$sid pos=$posDelta buf=$bufDelta rendered=$rendDelta, 触发救场")
                    onJankHandler(sid)
                    return@launch
                }
            }
        }
    }

    /**
     * 短窗口频繁 rebuffer 换线: 短时间内反复进缓冲达到阈值, 不等看门狗慢轮询,
     * 直接循环换下一路候选 CDN/编码节点(复用错误重试那条换路路径, 不消耗原地重载的
     * pollNext 候选池)。换线期间防重入, 一次换完留一个退避间隔再允许下一次。
     */
    fun noteRebufferSwitch() {
        if (st.disposed || st.paused || recovering.get() || reloadBusy.get()) return
        val now = System.currentTimeMillis()
        rebufferTimes.removeAll { now - it > REBUFFER_WINDOW_MS }
        rebufferTimes.add(now)
        if (rebufferTimes.size < REBUFFER_SWITCH_COUNT) return
        rebufferTimes.clear()
        val p = player ?: return
        val sid = playingSourceId ?: source?.id ?: return
        val cur = source
        if (!rebufferSwitchBusy.compareAndSet(false, true)) return
        scope.launch {
            try {
                val nextUrl = streamCache[cur?.url ?: ""]?.cycleNext()
                DiagLog.event("直播预览: 短窗口反复缓冲, 主动换下一路候选 id=$sid")
                val nextHls = nextUrl?.let { buildLiveMediaSource(it, cur?.isBilibiliStream ?: false, context, loadBytes) }
                if (nextHls != null) {
                    currentExpiresAt = parseExpires(nextUrl ?: "")
                    runCatching { p.setMediaSource(nextHls); p.prepare() }
                }
            } finally {
                kotlinx.coroutines.delay(RECOVER_GAP_MS)
                rebufferSwitchBusy.set(false)
            }
        }
    }

    /**
     * 为"当前正在播的这一路"起一个卡顿看门狗。
     * 创建新 player 时起一次; 原地重载(不换 player)之后也必须再起一次 ——
     * 看门狗触发后会自己 break 结束, 不重启的话原地重载救回来以后就再没人盯着,
     * 挨到下一次断网时画面冻住也不会有任何反应, 连加载图都不弹。
     */
    val startWatchdog: (androidx.media3.exoplayer.ExoPlayer, String, Long?) -> Unit = { exo, id, warmupOverride ->
        val sens = AerialSettings.jankSensitivity
        // 判死只认真冻住(看门狗内 bad=frozen), 档位差异只落在仍生效的两个维度:
        // 预热时长 warmupMs(起播/切流后多久开始盯) 与连续异常次数 streakNeeded(凑满几次才救场)。
        // 掉帧比例/低帧率阈值已不参与判死, 这里给固定值仅保留构造参数, 不再按档位区分。
        val warmupMs: Long; val streakNeeded: Int
        when (sens) {
            // 关闭: 最克制, 长预热、多累计; 宿主侧也不升级自动换源(只原地重载/兜底救场)
            AerialSettings.JankSensitivity.Off -> { warmupMs = 12000L; streakNeeded = 5 }
            // 低灵敏: 长预热、多累计, 尽量不被短暂停顿触发
            AerialSettings.JankSensitivity.Low -> { warmupMs = 10000L; streakNeeded = 4 }
            // 高灵敏: 短预热、少累计, 更早救场
            AerialSettings.JankSensitivity.High -> { warmupMs = 5000L; streakNeeded = 2 }
            // 中(默认): 预热 8s、连续 3 次(约 6s)异常才动
            else -> { warmupMs = 8000L; streakNeeded = 3 }
        }
        val dropBurstPercent = 18
        val renderedThreshold = 20L
        // 停掉旧看门狗(换源/重载), 再为新流起一个
        watchdogRef.value?.stop()
        val wd = PlaybackWatchdog(
            exo = exo,
            sourceId = id,
            // 预热期用来避开起播/切流那几秒的抖动。原地重载救回来时流已经在播、
            // 也刚对齐过位置, 不需要 8 秒预热 —— 否则刚恢复就又冻住这段时间完全无人盯。
            warmupMs = warmupOverride ?: warmupMs,
            dropBurstPercent = dropBurstPercent,
            renderedThreshold = renderedThreshold,
            streakNeeded = streakNeeded,
            isActive = {
                // 不能用 st.loading 当守卫: 疑似卡住会先把加载图挂上, 那样看门狗一停摆
                // 就永远等不到确认, 只能一直转圈。恢复中由 recovering 挡。
                !st.disposed && !st.paused && !recovering.get() && !idleWallpaper &&
                    player != null && source?.id == id && playingSourceId == id
            },
            // 守卫不满足时写明是哪一项, 下次日志能直接定性看门狗为什么不再判定
            isActiveReason = {
                when {
                    st.disposed -> "disposed"
                    st.paused -> "paused"
                    recovering.get() -> "recovering"
                    idleWallpaper -> "idle"
                    player == null -> "无播放器"
                    source?.id != id -> "源不符(source=${source?.id})"
                    playingSourceId != id -> "source 不符($playingSourceId)"
                    else -> null
                }
            },
            onJank = { sid -> onJankHandler(sid) },
            // 画面一停就先顶加载图; 判明只是短暂停顿(复核通过/异常消失)再收掉
            onSuspect = { suspected ->
                if (st.disposed) { /* 交给 dispose 收图 */ }
                else if (suspected) {
                    suspectHeld.set(true)
                    // 图和提示必须同一时刻出现: 以前图在"疑似卡住"就挂上, 提示却要等确认卡死
                    // (三次采样 + 复核 + 查开播) 才弹, 差五六秒, 看起来像两件不相干的事。
                    setLoading(true, "看门狗疑似卡住")
                    val name = currentPlayingName ?: source?.name
                    if (name != null && hintShown.compareAndSet(false, true)) {
                        showToast("正在尝试重新加载「$name」")
                    }
                } else if (!recovering.get()) {
                    suspectHeld.set(false)
                    setLoading(false, "看门狗复核通过")
                    // 只是短暂停顿: 提示状态复位, 下次真卡住时才会再提示一次
                    hintShown.set(false)
                }
            },
            hasFirstFrame = { frameShown || lastFirstFrameAt > 0L },
        )
        wd.start(scope)
        watchdogRef.value = wd
    }

    fun reloadInPlace(stalled: LiveSource) {
        if (!reloadBusy.compareAndSet(false, true)) return
        if (idleWallpaper || source == null) { reloadBusy.set(false); return }
        val p = player
        if (p == null || playingSourceId != stalled.id) {
            reloadBusy.set(false)
            return
        }
        // 进入重载: 撤掉缓冲超时任务, 避免它在恢复期间到点又误触发一次救场
        cancelStallWatch()
        cancelVeilDelay()
        scope.launch {
            // 从卡住这一刻起就挂上直播加载图(那张转圈图), 一路换 URL 期间不撤,
            // 只有真出画面才撤; 期间任何播放器报错都不弹"地址可能失效"。
            setLoading(true, "原地重载")
            recovering.set(true)
            // 正常情况提示已由看门狗在"疑似卡住"时弹过; 只有播放器先报错、看门狗还没判定时
            // 才由这里补一次, 保证一次恢复只提示一条。
            if (hintShown.compareAndSet(false, true)) {
                showToast("正在尝试重新加载「${stalled.name}」")
            }
            var startAt = android.os.SystemClock.elapsedRealtime()
            var loaded = false
            var handBack = false
            var selfRetry = false
            var rounds = 0
            // 本轮原地重载里连续未就绪的路数: 达到阈值就直接重拉 playinfo, 不把旧候选耗完
            var consecutiveBad = 0
            try {
                while (!st.disposed && !loaded &&
                    android.os.SystemClock.elapsedRealtime() - startAt < RECOVER_MAX_MS
                ) {
                    val waitStartAt = android.os.SystemClock.elapsedRealtime()
                    rounds++
                    val key = stalled.url ?: stalled.id
                    var cands = streamCache[key]
                    if (cands != null && cands.allUnhealthy()) {
                        streamCache.remove(key)
                        cands = null
                    }
                    var url = cands?.pollNext()
                    if (url == null) {
                        // 候选耗尽: 重拉 playinfo 取新签名地址, 最多 3 次
                        var fresh: List<String> = emptyList()
                        for (attempt in 1..3) {
                            fresh = withContext(Dispatchers.IO) { resolveCandidates(stalled, context) }
                            if (fresh.isNotEmpty()) break
                            kotlinx.coroutines.delay(2000)
                        }
                        if (fresh.isEmpty()) {
                            DiagLog.event("直播预览: ${stalled.id} 原地重载取流失败, 第 $rounds 轮")
                            // 取不到流先真探一次连通性: 路由器拉黑时系统 VALIDATED 位照样是连着的,
                            // 只看那一位会把断网说成"地址失效"。断网就挂着转圈等恢复, 不耗恢复时限。
                            if (!withContext(Dispatchers.IO) { SystemProbe.online(context) }) {
                                if (netHint.compareAndSet(false, true)) {
                                    showToast("网络已断开，正在等待恢复")
                                }
                                var waited = 0L
                                while (!st.disposed &&
                                    !withContext(Dispatchers.IO) { SystemProbe.online(context) }
                                ) {
                                    kotlinx.coroutines.delay(1000L)
                                    waited += 1000L
                                    if (waited % 15_000L == 0L) showToast("网络已断开，正在等待恢复")
                                }
                                netHint.set(false)
                                if (st.disposed) break
                                DiagLog.event("直播预览: ${stalled.id} 网络已恢复, 继续换流")
                                // 等网络这段时间不计入恢复时限, 否则拉黑久了会被 60s 直接判死
                                startAt = startAt + android.os.SystemClock.elapsedRealtime() - waitStartAt
                            }
                            kotlinx.coroutines.delay(RECOVER_GAP_MS)
                            continue
                        }
                        cands = StreamCandidates(fresh)
                        streamCache[key] = cands
                        url = cands.pollNext()!!
                    }
                    DiagLog.event("直播预览: ${stalled.id} 原地重载, 第 $rounds 轮 ${cands?.index ?: 0}/${cands?.urls?.size ?: 0} 路候选")
                    val hls = buildLiveMediaSource(url, stalled.isBilibiliStream, context, loadBytes)
                    // 不 release、不暂停: 上一轮最后一帧留在转圈图下面, 新流就绪后直接续播
                    val prepareAt = System.currentTimeMillis()
                    lastFirstFrameAt = 0L
                    p.setMediaSource(hls)
                    p.prepare()
                    // 等这一路起流(最多 8s); 播放器一报错立刻换下一路, 不空等
                    val tick = errorTick
                    // 计数器沿用旧 player, 先记本轮基准: 必须有"新渲染出的帧"才算真起来,
                    // 不能只看 STATE_READY + 缓冲够 —— 签名过期的流能短暂 READY 进缓冲, 一帧都不出就冻住。
                    // 首帧回调时间戳作交叉验证: 计数器残留时以本轮新到的首帧信号为准。
                    val renderBase = try {
                        (p.videoDecoderCounters?.also { it.ensureUpdated() }?.renderedOutputBufferCount ?: 0L).toLong()
                    } catch (t: Throwable) { 0L }
                    var ready = false
                    var renderedFinal = renderBase
                    val deadline = System.currentTimeMillis() + 8_000
                    while (System.currentTimeMillis() < deadline) {
                        kotlinx.coroutines.delay(200)
                        if (errorTick != tick) break
                        val renderedNow = try {
                            (p.videoDecoderCounters?.also { it.ensureUpdated() }?.renderedOutputBufferCount ?: 0L).toLong()
                        } catch (t: Throwable) { renderBase }
                        renderedFinal = renderedNow
                        val sawNewFrame = renderedNow > renderBase || lastFirstFrameAt > prepareAt
                        if (p.playbackState == Player.STATE_READY &&
                            p.bufferedPosition - p.currentPosition >= 1500L &&
                            sawNewFrame
                        ) { ready = true; break }
                    }
                    // 流协议与本轮出帧计数: FLV 路线计数器若一直为 0, 看门狗就缺一路判活依据, 真机日志可核。
                    val proto = url.substringBefore('?').substringAfterLast('.', "?")
                    if (ready) {
                        // 不能 seekTo(bufferedPosition): 那是缓冲的最末端, 前面一秒数据都没有,
                        // 一起播立刻就再饿一次 —— 表现就是"加载完 1~2 秒又卡"。往回留 2 秒安全垫。
                        p.seekTo(
                            (p.bufferedPosition - RECOVER_SEEK_BACK_MS)
                                .coerceAtLeast(p.currentPosition.coerceAtLeast(0L))
                        )
                        StreamHealth.markGood(url)
                        recoverAttempt.set(0)
                        consecutiveBad = 0
                        lastErrorIsBadHttp = false
                        currentExpiresAt = parseExpires(url)
                        DiagLog.i("直播预览: ${stalled.id} 原地重载就绪(第 $rounds 轮) proto=$proto 新帧=${renderedFinal - renderBase}(base=$renderBase)")
                        loaded = true
                        // 看门狗触发后已经 break 结束, 原地重载没换 player, 这里必须重新挂上看门狗,
                        // 否则救回来以后就没人再盯着, 下一次断网冻住连加载图都不会弹。
                        // 预热用短档: 刚恢复就又卡的情况要能立刻被发现。
                        startWatchdog(p, stalled.id, RELOAD_WARMUP_MS)
                        // 跨横跳累计兜底同样要重挂: 重载期间旧 watch 被取消, 不补挂的话
                        // 恢复后再次挂死时这条链路是离线的。
                        armStallWatch()
                    } else {
                        StreamHealth.markBad(url)
                        consecutiveBad++
                        DiagLog.event("直播预览: ${stalled.id} 第 $rounds 轮未就绪(连续 $consecutiveBad 路), 换下一路")
                        if (lastErrorIsBadHttp) {
                            // 坏 HTTP 状态(403/404): 同批候选共用签名/节点, 往往整批被拒, 不再逐个试
                            // 剩余旧地址, 直接清缓存重拉 playinfo 拿新签名, 省掉两路坏路试错。
                            streamCache.remove(key)
                            consecutiveBad = 0
                            DiagLog.event("直播预览: ${stalled.id} 遇坏 HTTP 状态, 立即放弃旧候选重新取流")
                            kotlinx.coroutines.delay(RECOVER_GAP_MS_FAST)
                        } else if (consecutiveBad >= RELOAD_REFETCH_AFTER_BAD) {
                            // 连续几路都起不来: 这组旧签名/节点整体已失效, 清掉缓存候选,
                            // 下一轮直接重拉 playinfo 拿新签名, 不再把剩下的坏地址挨个试一遍。
                            streamCache.remove(key)
                            consecutiveBad = 0
                            DiagLog.event("直播预览: ${stalled.id} 连续 $RELOAD_REFETCH_AFTER_BAD 路未就绪, 放弃旧候选重新取流")
                            kotlinx.coroutines.delay(RECOVER_GAP_MS)
                        } else {
                            kotlinx.coroutines.delay(RECOVER_GAP_MS)
                        }
                    }
                }
                if (!loaded && !st.disposed) {
                    // 全部候选轮完还没起来: 先再探一次网络和下播状态。有网且源仍在开播就不退壁纸,
                    // 退避后自己再来一轮; 真断网/已下播才撤转圈, 交回救场流程换源或等网络恢复。
                    val onlineNow = withContext(Dispatchers.IO) { SystemProbe.online(context) }
                    val offlineNow = if (onlineNow) {
                        withContext(Dispatchers.IO) { checkIfOffline(stalled, context) }
                    } else true
                    if (!onlineNow || offlineNow) {
                        DiagLog.event("直播预览: ${stalled.id} 恢复 ${RECOVER_MAX_MS / 1000}s 未成功(网=${onlineNow} 下播=${offlineNow}), 交回救场流程")
                        setLoading(false, "重载失败交回救场")
                        showToast("「${stalled.name}」暂时无法播放，请稍后再试")
                        // 交给救场流程前先把看门狗挂回去: 否则之后又断网时没人盯着, 不会有任何反应
                        startWatchdog(p, stalled.id, RELOAD_WARMUP_MS)
                        handBack = true
                    } else {
                        DiagLog.event("直播预览: ${stalled.id} 本轮恢复未成功, 有网且未下播, 进入退避重试")
                        selfRetry = true
                    }
                }
            } catch (t: Throwable) {
                DiagLog.event("直播预览: 原地重载异常: ${t.message}")
                setLoading(false, "重载异常")
            } finally {
                val elapsedMs = android.os.SystemClock.elapsedRealtime() - startAt
                DiagLog.i("直播预览: ${stalled.id} 重载收尾 loaded=$loaded handBack=$handBack selfRetry=$selfRetry 轮次=$rounds 耗时=${elapsedMs}ms")
                if (loaded) setLoading(false, "重载就绪")
                recovering.set(false)
                // 重载结束清掉看门狗嫌疑持有: 否则残留的 suspectHeld 会挡住后续缓冲恢复时的遮罩撤销。
                suspectHeld.set(false)
                if (loaded || handBack) hintShown.set(false)
                reloadBusy.set(false)
            }
            when {
                handBack -> retryStall(stalled.id)
                selfRetry && !st.disposed -> {
                    // 退避指数增长: 5s → 10s → 20s, 封顶 30s; 期间保持加载图, 不弹失败提示。
                    val attempt = recoverAttempt.incrementAndGet()
                    val backoff = minOf(RECOVER_BACKOFF_BASE_MS * (1L shl (attempt - 1)), RECOVER_BACKOFF_MAX_MS)
                    DiagLog.event("直播预览: ${stalled.id} 第 $attempt 次退避重试, 等待 ${backoff / 1000}s")
                    // 退避等待窗口内旧看门狗/累计兜底已随重载取消: 先把看门狗挂回去, 避免这段时间
                    // 再次挂死无人盯; 累计兜底等就绪后由下一轮重载流程补挂。
                    startWatchdog(player ?: p, stalled.id, RELOAD_WARMUP_MS)
                    scope.launch {
                        kotlinx.coroutines.delay(backoff)
                        if (!st.disposed) reloadInPlace(stalled)
                    }
                }
            }
        }
    }

    /**
     * 签名临近到期前主动续签: 不等服务端 403 断流。同实例换 MediaSource, 不 release、不暂停,
     * 旧流继续播到新流出帧; 不挂转圈图、不弹提示, 尽量平滑。新流起不来就保持现状,
     * 交回 onPlayerError / 看门狗 / 心跳的既有兜底。
     */
    fun renewSignature(s: LiveSource) {
        if (!renewBusy.compareAndSet(false, true)) return
        val p = player
        if (p == null || playingSourceId != s.id) { renewBusy.set(false); return }
        scope.launch {
            try {
                val fresh = withContext(Dispatchers.IO) { resolveCandidates(s, context) }
                val next = fresh.firstOrNull() ?: return@launch
                // 新签名候选入缓存, 供后续原地重载轮换, 不消耗旧的那批快过期地址。
                streamCache[s.url ?: ""] = StreamCandidates(fresh)
                val hls = buildLiveMediaSource(next, s.isBilibiliStream, context, loadBytes)
                val prepareAt = System.currentTimeMillis()
                lastFirstFrameAt = 0L
                val renderBase = try {
                    (p.videoDecoderCounters?.also { it.ensureUpdated() }?.renderedOutputBufferCount ?: 0L).toLong()
                } catch (t: Throwable) { 0L }
                p.setMediaSource(hls)
                p.prepare()
                var ready = false
                val deadline = System.currentTimeMillis() + 8_000
                while (System.currentTimeMillis() < deadline) {
                    kotlinx.coroutines.delay(200)
                    if (st.disposed || playingSourceId != s.id) return@launch
                    val renderedNow = try {
                        (p.videoDecoderCounters?.also { it.ensureUpdated() }?.renderedOutputBufferCount ?: 0L).toLong()
                    } catch (t: Throwable) { renderBase }
                    val sawNewFrame = renderedNow > renderBase || lastFirstFrameAt > prepareAt
                    if (p.playbackState == Player.STATE_READY &&
                        p.bufferedPosition - p.currentPosition >= 1500L && sawNewFrame
                    ) { ready = true; break }
                }
                if (ready) {
                    currentExpiresAt = parseExpires(next)
                    StreamHealth.markGood(next)
                    DiagLog.i("直播预览: 签名续签就绪 id=${s.id}")
                    startWatchdog(p, s.id, RELOAD_WARMUP_MS)
                } else {
                    StreamHealth.markBad(next)
                    DiagLog.event("直播预览: 签名续签未就绪 id=${s.id}")
                }
            } catch (t: Throwable) {
                DiagLog.event("直播预览: 签名续签异常: ${t.message}")
            } finally {
                renewBusy.set(false)
            }
        }
    }

    fun handleStall(id: String) {
        // 待机/源为空/播放器已释放: 旧看门狗或心跳残留的救场回调不得再查开播、重载, 否则会把
        // 已撤下的加载遮罩重新挂回(kids 切走当前源时复现)。
        if (idleWallpaper || source == null || player == null) {
            DiagLog.i("直播预览: $id 救场跳过(待机/空源/无播放器 idle=$idleWallpaper source=${source?.id})")
            return
        }
        if (!stallBusy.compareAndSet(false, true)) return
        val stalled = sourcesNow().firstOrNull { it.id == id } ?: source
        if (stalled == null) {
            stallBusy.set(false)
            return
        }
        scope.launch {
            try {
                // 网络本身断开时重载毫无意义: 候选地址和 playInfo 都拉不通, 只会白白重建一轮
                // 并把 30 秒窗口的救场次数用掉, 提前耗尽升级切源的机会。等网络回来再换流。
                // 用可达性而不是 transport: 断路由器外网时 WiFi 仍连着, kind 还是 Wifi。
                if (!withContext(Dispatchers.IO) { SystemProbe.online(context) }) {
                    DiagLog.event("直播预览: ${stalled.id} 卡住且网络不可达, 等待网络恢复后重载")
                    showToast("网络已断开，正在等待恢复")
                    var waited = 0L
                    var lastHint = 0L
                    var aliveNow = false
                    // 断网期间不重试、不切备用源: 这些操作在不通的网络上都拉不通, 只会把候选
                    // 和救场次数用光。一直等到网络恢复再原地换流; 预览离开(disposed)就退出。
                    while (!st.disposed && !aliveNow) {
                        kotlinx.coroutines.delay(1000L)
                        waited += 1000L
                        // 探测有 800ms 上限, 放 IO 线程, 别卡主线程动画
                        aliveNow = withContext(Dispatchers.IO) { SystemProbe.online(context) }
                        if (waited - lastHint >= 15_000L) {
                            lastHint = waited
                            showToast("网络已断开，正在等待恢复")
                        }
                    }
                    if (st.disposed) return@launch
                    DiagLog.event("直播预览: ${stalled.id} 网络已恢复, 重新加载")
                    reloadInPlace(stalled)
                    return@launch
                }
                DiagLog.i("直播预览: ${stalled.id} 卡住, 正在检查是否仍在开播")
                val offline = withContext(Dispatchers.IO) { checkIfOffline(stalled, context) }
                onStatusRefresh()
                val sens = AerialSettings.jankSensitivity
                // 每次救场(重载或换源)都记一笔, 30 秒窗口内的次数决定要不要升级成看门狗换源
                val times = noteRecover()
                when {
                    // 下播: 纯就近转移到当前卡附近的已开播源(不预设固定兜底台); 本轮已试过起不来的
                    // 源排除掉, 顺延下一个就近开播源。所有可选直播源都下播/起不来, 进入待机壁纸态。
                    offline -> {
                        val next = nearestLive(exclude = setOf(stalled.id) + triedIds.value)
                        if (next != null) {
                            triedIds.value = triedIds.value + stalled.id
                            onPickSource(next.id)
                            showToast("「${stalled.name}」已下播，请观看「${next.name}」")
                            DiagLog.event("直播预览: ${stalled.id} 已下播, 就近切到 ${next.id}")
                        } else {
                            // 焦点仍留在直播卡上, 预览位退回壁纸; 提示走全局胶囊(待机后预览不销毁)。
                            enterIdleWallpaper()
                            DiagLog.event("直播预览: 没有剩余开播源, 进入待机壁纸态")
                        }
                    }
                    // 还在开播: 先重载; 看门狗开着且 30 秒内救场超过 3 次(第 4 次起),
                    // 才升级成真正的看门狗换源(非下播兜底, 优先挑仍开播的源)。
                    else -> {
                        val escalate = sens != AerialSettings.JankSensitivity.Off && times >= STALL_ESCALATE_TIMES
                        val target = if (escalate && stalled.id != CCTV_ID) {
                            suppressSwitchToast = true
                            onFallback()
                        } else null
                        if (target != null) {
                            showToast("「${stalled.name}」卡顿严重，已切换至「$target」")
                            DiagLog.event("直播预览: ${stalled.id} 30 秒内卡住 $times 次, 看门狗已切到 $target")
                        } else {
                            // 还在开播: 原地换流重载, 不重建播放器; 30 秒窗口次数由 noteRecover 统计,
                            // 到阈值才升级成 onFallback 切源。提示由 reloadInPlace 按耗时决定(快恢复不弹)。
                            reloadInPlace(stalled)
                            DiagLog.event("直播预览: ${stalled.id} 仍在开播, 原地重载(30 秒内第 $times 次)")
                        }
                    }
                }
            } catch (t: Throwable) {
                DiagLog.event("直播预览: 卡顿处理失败: ${t.message}")
            } finally {
                stallBusy.set(false)
            }
        }
    }
    // 现在 handleStall 已定义, 把重载失败的回落入口接上
    retryStall = { id -> handleStall(id) }
    onJankHandler = { id -> handleStall(id) }

    LaunchedEffect(source?.url, restartSignal, externalReload, stopTick) {
        if (source == null) {
            player?.release(); player = null
            watchdogRef.value?.stop()
            stallWatchJob?.cancel(); stallWatchJob = null
            veilDelayJob?.cancel(); veilDelayJob = null
            DiagLog.i("预览 effect 跳过: 源为空")
            return@LaunchedEffect
        }
        // 全灭待机(所有源都已下播/起不来): 待机期间不再被 source 变化、轮询或兜底信号拽去重起流,
        // 只等待机唤醒链路把 idleWallpaper 置 false 后再正常取流; 否则会在已下播源上反复转圈重试。
        if (idleWallpaper) {
            DiagLog.i("预览 effect 跳过: 全灭待机 id=${source.id}")
            return@LaunchedEffect
        }
        // 已经不在前台(去了别的应用/桌面退到后台): 不取流、不建播放器, 等回来重来一遍。
        if (st.paused || !lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            DiagLog.i("预览 effect 跳过: 不在前台 id=${source.id}")
            return@LaunchedEffect
        }
        // 切回当前正在播放的源(onRevert): 不重新加载, 继续用现有player, 避免画面声音回溯;
        // externalReload > 0 表示画质等偏好刚改过, 同样要重新取流。卡住的原地重载不走这个 effect。
        if (externalReload == 0 && source.id == playingSourceId && player != null && !pendingSoftwareRebuild.get()) {
            // 换源时旧的一路先停过声(见下), 回到它身上就接着放。
            if (player?.playWhenReady == false && !st.paused &&
                lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            ) player?.playWhenReady = true
            DiagLog.i("预览 effect 跳过: 已在播放 ${source.id}")
            return@LaunchedEffect
        }

        pendingSoftwareRebuild.set(false)
        reclaimRebuild.set(false)
        // 新一轮起流/重载/切源: 清掉上一路遗留的坏 HTTP 标记, 避免旧 403 把新一路的失败
        // 也归类成"整批被拒"。同一轮内换候选不在这里清(见 onPlayerError 候选轮换处)。
        lastErrorIsBadHttp = false
        DiagLog.i("预览 effect 进入 id=${source.id} url=${source.url} player=${if (player != null) "已绑定" else "无"}")
        // 切源过渡: 保留上一路末帧的模糊截图与宽高比垫在留边处, 新流模糊帧/宽高比就绪后再覆盖。
        // 这里不再清成 null/0: 清掉后加载期留边会透出下层壁纸, 且尺寸未知分支把旧帧拽满整屏(拉伸)。
        // 切源并存计时: 进入新一轮取流即记起点, 待新流就绪、旧 player 释放时算两路解码器并存时长。
        val switchEnteredAt = System.currentTimeMillis()
        // 新一轮起流/重载/切源: 先撤掉上一路挂着的缓冲超时任务, 避免旧任务对新流误触发救场
        cancelStallWatch()
        cancelVeilDelay()


        // 冷启动: 直播预览也是个硬件解码器, 别和开屏动画同时起播(实测首列直播预览+视频壁纸
        // 时过渡一卡一卡; 把预览挪到第≥2列就顺, 就是因为起播时机错开了)。等揭开后再走下面。
        while (!BootVeil.revealed) kotlinx.coroutines.delay(100)
        DiagLog.i("预览 effect 遮罩已揭下 id=${source.id}")

        // 从普通卡移进直播卡才等动画: 卡片缩放是临界阻尼弹簧, 早一步建 ExoPlayer 会和它抢主线程。
        // 已经在播的时候切换源(player 仍绑着)不必再等 —— 那股"等 0.8 秒"的迟滞会白加在切换上。
        if (player == null) kotlinx.coroutines.delay(PREVIEW_ENTER_MS)

        // 加载遮罩：始终显示加载图, 直到新流就绪
        setLoading(true, "起流/切源")
        // 新流起播期先置未就绪: 心跳兜底这段时间不判死, 交给起流超时与首帧观察, 避免起播慢被抢重载。
        st.ready = false
        // 首起播(冷启动/回到预览卡第一次, 还没有旧 player)与运行中切换分开计时:
        // 冷启动要和壁纸影片、图标网格、状态轮询抢资源, 解码器也没热, 出帧天然慢; 用同一个
        // 15s 窗口容易把"起播慢"误判成坏源。首起播放宽到 25s, 切换仍保持 15s。
        val firstRun = player == null
        val loadTimeoutMs = if (firstRun) 25_000L else 15_000L
        // 起流超时截止点: 换候选后顺延一个单路预算, 总时长封顶; 独立兜底协程与起流等待循环共读。
        val startMs = System.currentTimeMillis()
        val streamDeadline = java.util.concurrent.atomic.AtomicLong(startMs + loadTimeoutMs)

        // 冷启动首起播错峰: 等首屏稳定(网格/贴图落定、壁纸解码器先热起来)再建播放器, 避免
        // 两路硬解同一秒冷启动把刚拉起的直播拖到卡住、触发看门狗重载。运行中切换不等。
        if (firstRun && !gateOpen()) {
            DiagLog.i("预览 effect 等待 bootStable id=${source.id}")
            // 读的是 gateOpen() 里的 vm.bootStable 本身, 它翻转时 snapshotFlow 才会重新取值;
            // 这里必须再套一层"超时兜底": 闸门万一因为别的路径没置真, 也不能把首起播永远按住。
            withTimeoutOrNull(3_000) {
                androidx.compose.runtime.snapshotFlow { gateOpen() }.first { it }
            }
            DiagLog.i("预览 effect bootStable 就绪 id=${source.id} open=${gateOpen()}")
        }

        // 起流前先核查当前源是否已下播/无流: 确认离线直接就近顺延开播源, 不建播放器、不走解析
        // 重试与首起播超时。查不到(false)照常起流, 避免网络抖动/接口偶发误切。
        if (source.isBilibiliStream) {
            val offlineNow = withContext(Dispatchers.IO) { checkIfOffline(source, context) }
            if (offlineNow) {
                DiagLog.event("直播预览: ${source.id} 起流前已下播/无流, 就近顺延")
                setLoading(false, "已下播")
                val next = pickNextLiveOrLeave(source.id, true)
                if (next != null) showToast("「${source.name}」已下播，请观看「$next」")
                suppressSwitchToast = false
                return@LaunchedEffect
            }
        }

        if (externalReload != lastReload) {
            streamCache.clear()
            lastReload = externalReload
        }
        val cacheKey = source.url ?: ""
        var cands = streamCache[cacheKey]
        // 缓存候选整池都不可用(签名过期/全冷却): 旧地址不再兜底取用, 清掉重拉 playinfo 拿新签名。
        if (cands != null && cands.allUnhealthy()) {
            DiagLog.i("直播预览: 缓存候选已过期或全不可用, 清缓存重拉 id=${source.id}")
            streamCache.remove(cacheKey)
            cands = null
        }
        var streamUrl: String? = cands?.pollNext()
        if (streamUrl == null) {
            // 解析新流候选, 最多重试 5 次(网络刚恢复/待机回来可能需要等)
            var fresh: List<String> = emptyList()
            for (attempt in 1..5) {
                fresh = withContext(Dispatchers.IO) { resolveCandidates(source, context) }
                if (fresh.isNotEmpty()) break
                kotlinx.coroutines.delay(2000)
            }
            // 只缓存成功的候选, 失败不缓存(避免下次直接读空)
            if (fresh.isNotEmpty()) {
                cands = StreamCandidates(fresh)
                streamCache[cacheKey] = cands
                streamUrl = cands.pollNext()
            }
        }
        DiagLog.i("直播预览: 取流地址 = $streamUrl")
        DiagLog.i("直播预览: 候选 ${cands?.index ?: 0}/${cands?.urls?.size ?: 0} 首起播=$firstRun")
        // 缓存复用路径也要打全量池清单: 新解析走 fetch 内候选轨打点, 这里补被缓存命中、没重拉 playinfo 的房,
        // 离线可直接数出池内有几条 AVC/HEVC、各自封装协议与节点、取用顺序。
        cands?.let { DiagLog.i("直播预览: 缓存候选池 ${it.urls.size} 条: ${describePool(it.urls)}") }
        // 把当前有序候选共享给手机端「电视直给」模式; 换路不改变候选池, 重载刷新后下次进入再同步。
        cands?.let { LiveStreamShare.update(source.id, it.urls) }

        if (streamUrl == null) {
            // 解析失败(可能已下播或网络未就绪)
            DiagLog.i("直播预览: 取流地址解析失败")
            setLoading(false, "取流失败")
            val offline = withContext(Dispatchers.IO) { checkIfOffline(source, context) }
            if (player != null && !oldSourceOffline()) {
                // 切换源失败：回退到旧源(本来就在播), 把刚才停下的声音放回来
                player?.playWhenReady = true
                playingSourceId?.let { onRevert(it) }
                // 手动切到新源失败: 旧源是否健康都给一句提示, 说明新源没起来、仍在看旧源;
                // 文案按新源归类, 不误报当前在看的旧源。
                showToast(failureToast(offline = offline, hasOld = true, oldLabel = currentPlayingName))
                onRevertFail()
            } else {
                // 首次加载失败, 或旧源也已下播: 下播则就近顺延下一个开播源, 非下播走备用源兜底。
                // 旧源已下播时不能退回死路——退回后 player 绑死路, effect 走"已在播放"跳过不再重试。
                DiagLog.event("直播预览: 加载失败, 切换到下一个可用源")
                val target = pickNextLiveOrLeave(source?.id, offline || oldSourceOffline())
                if (target != null) showToast(failureToast(offline = offline || oldSourceOffline(), hasOld = false, fallbackLabel = target))
            }
            // 失败路径没走到成功切换的 reset, 这里补回, 避免下次用户主动切源被 suppress
            suppressSwitchToast = false
            return@LaunchedEffect
        }

        // 轨道选择不锁分辨率/码率: 不设 maxVideoSize 上限, 让 ExoPlayer 按网络与设备自适应选档,
        // 高分辨率/高码率轨能被正常选中(之前硬锁 1920x1080 会把 2K/高码率轨压掉)。
        val trackSelector = androidx.media3.exoplayer.trackselection.DefaultTrackSelector(context)
        val exo = ExoPlayer.Builder(context)
            // 硬解初始化失败时自动退到软解(下一个解码器)。TCL 上实测同一路低码率直播在硬解
            // 上反复 DECODER_INIT_FAILED / FAILED_RUNTIME_CHECK, 一帧都不出; 允许回退后
            // 还有软解这条路能播, 而不是整路源直接判失败。
            .setRenderersFactory(
                RecordingRenderersFactory(context, forceSoftware)
                    .setEnableDecoderFallback(true)
            )
            .setTrackSelector(trackSelector)
            .setLoadControl(
                androidx.media3.exoplayer.DefaultLoadControl.Builder()
                    // 低延迟取向: 缓冲余量收窄, 不囤积长缓冲, 压低端到端直播延迟。
                    // - minBuffer 1.5s / maxBuffer 6s: 实测稳态囤积峰值近 12s、liveOffset 钉在 9.9s,
                    //   压到 6s(约 1.5 个 4s 分片)吸收短暂抖动即可, 不再囤满 10s;
                    // - bufferForPlayback 1s: 起播/切源尽量快;
                    // - bufferForPlaybackAfterRebuffer 1.5s: 卡缓冲后较快回到播放。
                    .setBufferDurationsMs(1500, 6000, 1000, 1500)
                    // 不保留回放 back-buffer，省内存(直播不需要回看)
                    .setBackBuffer(0, false)
                    .build()
            )
            .build()
        // 直播流保持原宽高比完整适配(contain), 不拉伸也不裁剪; 非 16:9 源在非 16:9 屏上两侧/上下留边,
        // 留边处由下层模糊首帧背景与壁纸兜住, 不再把画面拽满整个 surface。
        exo.videoScalingMode = C.VIDEO_SCALING_MODE_SCALE_TO_FIT
        var readyListener: Player.Listener? = null
        try {
        lastFirstFrameAt = 0L
        loadBytes.set(0L)
        // 重置字节基线: 否则下一拍拿旧累计值当基准, 新流从 0 起算会算出负增量码率。
        hbLastBytes = -1L
        hbLastBytesAt = 0L
        val hls = buildLiveMediaSource(streamUrl, source.isBilibiliStream, context, loadBytes)

        // 等待新流READY且缓冲足够(至少3秒)再切换，避免开播后卡缓冲
        var ready = false
        // 超时兜底, 避免永远卡住; 窗口按首起播/切换分开(见 loadTimeoutMs)。截止点随换候选顺延。
        scope.launch {
            while (!ready && !st.disposed && !recovering.get() &&
                System.currentTimeMillis() < streamDeadline.get()
            ) {
                kotlinx.coroutines.delay(500)
            }
            if (st.disposed) return@launch
            // 恢复中: 原地重载自己在管换地址与超时, 这里的独立兜底不要再触发一次切备用源/弹失效提示。
            if (recovering.get()) return@launch
            if (!ready) {
                val hasOld = player != null && player !== exo
                DiagLog.event("直播预览: 加载超时 ${loadTimeoutMs / 1000}s (${if (firstRun) "首次" else "切换"}), hasOld=$hasOld 旧源下线=${oldSourceOffline()}")
                setLoading(false, "起流超时")
                val offline = withContext(Dispatchers.IO) { checkIfOffline(source, context) }
                // 卡死兜底: 独立探测清单/首分片, 坐实是 403、超时还是空分片, 不改动播放器状态。
                withContext(Dispatchers.IO) { probeLiveLink(streamUrl) }
                if (hasOld && !oldSourceOffline()) {
                    // 切换新源失败: 回退到旧源(本来就在播), 不就近挑别的台; 先释放卡在加载的新播放器, 避免双解码器占住。
                    exo.release()
                    transientTexture = false
                    player?.playWhenReady = true
                    suspectHeld.set(false)
                    playingSourceId?.let { onRevert(it) }
                    // 手动切到新源超时失败: 旧源健康与否都提示一句, 文案归新源。
                    showToast(failureToast(offline = offline, hasOld = true, oldLabel = currentPlayingName))
                    onRevertFail()
                } else {
                    val target = pickNextLiveOrLeave(source?.id, offline)
                    if (target != null) showToast(failureToast(offline = offline, hasOld = hasOld, fallbackLabel = target, oldLabel = currentPlayingName, httpRejected = lastErrorIsBadHttp))
                }
                suppressSwitchToast = false
            }
        }
        readyListener = object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                // 记下源宽高比(含像素宽高比), 供视频层 contain 排版; 尺寸未知置 0 由布局先铺满。
                // 旋转 90/270° 的流显示时宽高要互换, 否则矩形偏窄/偏宽, 边缘露出未覆盖的解码器默认绿条。
                val rotated = videoSize.unappliedRotationDegrees == 90 || videoSize.unappliedRotationDegrees == 270
                val w = if (rotated) videoSize.height else videoSize.width
                val h = if (rotated) videoSize.width else videoSize.height
                val ratio = if (w > 0 && h > 0) w * videoSize.pixelWidthHeightRatio / h else videoAspect
                DiagLog.i(
                    "直播预览: 视频尺寸 id=${source?.id} 原生=${videoSize.width}x${videoSize.height} " +
                        "rot=${videoSize.unappliedRotationDegrees} pxRatio=${videoSize.pixelWidthHeightRatio} " +
                        "互换=$rotated 显示=${w}x${h} ratio=$ratio"
                )
                // 比例变化只在"已经出帧"后才立刻应用, 或者 SurfaceView 通路(切源本来就是黑层, 没有
                // 旧帧会被拉伸)。TextureView 通路要保住旧末帧: 先挂起, 等新流首帧渲染完再一次性换,
                // 否则切换到不同比例的源时, 旧末帧会被按新比例拉一下, 看着就是一段拉伸动画。
                if (frameShown || AerialSettings.surfaceViewRender) {
                    videoAspect = ratio
                } else {
                    pendingAspect = ratio
                }
            }
            override fun onRenderedFirstFrame() {
                lastFirstFrameAt = System.currentTimeMillis()
                if (bindSurfaceAt > 0L) {
                    DiagLog.i("直播预览: 切源黑段 绑surface→首帧=${lastFirstFrameAt - bindSurfaceAt}ms id=${source.id}")
                }
                DiagLog.i("直播预览: 首帧 id=${source.id} player=${if (player === exo) "已绑定" else "未绑定"}")
                frameShown = true
                // 新流首帧已在 TV 上出画: 复位临时通路, 视图翻回 SurfaceView 直出。
                transientTexture = false
                // 挂起的比例此刻才上: 新画面已经在, 换成正确比例不会让旧画面被拉伸。
                if (pendingAspect > 0f) {
                    videoAspect = pendingAspect
                    pendingAspect = 0f
                }
                // 垫图此刻才跟着换到这一路: 在此之前用户看的还是旧源, 垫图不能先变。
                posterId = source.id
                // 间隙预解码的新源垫片若已就绪, 此刻提交; 翻回 SV 时下层已有垫图, 不透壁纸。
                if (pendingPosterId == source.id && pendingPoster != null) {
                    blurFrame = pendingPoster
                }
                // 新画面已经在屏幕上了, 白幕可以退。但要等垫图落位再退 —— 顺序反了就会
                // "白幕一淡露出上一路的模糊图标": posterId 虽然同帧就换了, 真正的模糊图还得
                // 走 loadPoster 解码 + frost, 实测慢盒子上首帧到垫图落位差 20~40ms, 而白幕
                // 240ms 淡出前段正好压在这段窗口上。这里先让白幕多按 veilHoldMs, 等垫图换稳,
                // 再开始淡出, 用户感知不到(白幕只是多留几十毫秒), 但不会露旧台的图。
                // 这里不等 setLoading, 因为遮罩可能因 recovering/reloadBusy 被有意保留,
                // 而白幕留着就是一整屏白, 比黑屏更糟。
                dismissVeil(veilHoldMs)
                logDeviceDecoders()
                logTrackCodecs(exo)
                // 出帧兜底: 真出画面后遮罩若仍残留, 主动撤下。重载/恢复真忙态保留; 嫌疑持有在出帧后解除。
                if (!st.disposed && st.ready && !recovering.get() && !reloadBusy.get()) {
                    if (suspectHeld.get()) suspectHeld.set(false)
                    setLoading(false, "首帧出帧兜底")
                } else if (st.loading) {
                    DiagLog.i("直播预览: 首帧出帧但遮罩保留 ready=${st.ready} recovering=${recovering.get()} reload=${reloadBusy.get()} suspect=${suspectHeld.get()} id=${source.id}")
                }
            }
            override fun onIsLoadingChanged(isLoading: Boolean) {
                // 缓冲状态事件驱动转圈: 进入缓冲即时上遮罩, 缓冲恢复即收起, 不再等看门狗下一轮
                // 轮询采样。首起播(ready=false)、恢复中、后台/disposed 期间不干预, 由对应流程管遮罩。
                if (st.disposed || st.paused || recovering.get()) return
                if (player !== exo || !st.ready) return
                if (isLoading) {
                    // 进缓冲挂跨横跳累计兜底: 累计无进展到点就走救场(对标 BT buffering-stall 定时器)
                    armStallWatch()
                    // 短窗口反复卡缓冲: 达阈值主动换下一路候选节点
                    noteRebufferSwitch()
                    // 切片拉取的几百毫秒抖动不该闪加载图: 先不挂图, 延迟一小段确认仍在缓冲再上遮罩;
                    // 期间回 READY 或继续出帧就取消, 不挂转圈。
                    val basePos = exo.currentPosition
                    val baseRendered = try {
                        (exo.videoDecoderCounters?.also { it.ensureUpdated() }?.renderedOutputBufferCount ?: 0L).toLong()
                    } catch (t: Throwable) { 0L }
                    DiagLog.i("直播预览: 进缓冲 id=${source.id} pos=$basePos buf=${exo.bufferedPosition} rendered=$baseRendered")
                    veilDelayJob?.cancel()
                    veilDelayJob = scope.launch {
                        kotlinx.coroutines.delay(BUFFER_VEIL_DELAY_MS)
                        if (!st.disposed && !st.paused && player === exo && st.ready && exo.isLoading) {
                            val posNow = exo.currentPosition
                            val renderedNow = try {
                                (exo.videoDecoderCounters?.also { it.ensureUpdated() }?.renderedOutputBufferCount ?: 0L).toLong()
                            } catch (t: Throwable) { 0L }
                            val posDelta = posNow - basePos
                            val rendDelta = renderedNow - baseRendered
                            // 延迟窗口内画面没断(位置在走或解码器仍在出帧): 只是切片拉取抖动, 不挂转圈。
                            val stillAlive = posDelta >= HEARTBEAT_POS_MIN_MS || rendDelta > 0L
                            if (!stillAlive) {
                                setLoading(true, "缓冲确认挂图")
                                DiagLog.i("直播预览: 缓冲确认挂图 id=${source.id} pos=$posDelta rendered=$rendDelta")
                            }
                        }
                    }
                } else {
                    // 缓冲恢复: 看门狗嫌疑仍持有时不收遮罩, 留给它复核后自行收/留。
                    // 注意: 不再在这里撤累计兜底协程 —— 回 READY 不代表流恢复, 累计要继续跑。
                    DiagLog.i("直播预览: 缓冲恢复 id=${source.id} pos=${exo.currentPosition} buf=${exo.bufferedPosition}")
                    veilDelayJob?.cancel()
                    veilDelayJob = null
                    if (suspectHeld.get()) {
                        DiagLog.i("直播预览: 缓冲恢复被嫌疑持有挡住, 留待看门狗复核撤图 id=${source.id}")
                    } else {
                        setLoading(false, "缓冲恢复")
                    }
                }
            }
            override fun onPlaybackStateChanged(state: Int) {
                DiagLog.i("直播预览: 状态迁移 id=${source.id} ${playerStateName(state)} loading=${exo.isLoading}")
                if (state == Player.STATE_READY) {
                    // 回到 READY: 不清零累计兜底, 也不取消它 —— 单帧 READY 不代表真恢复。
                    retryCount = 0
                    // 注意: 不能把"已经出帧"当成绑定 surface 的前置条件。surface 是在 ready 之后
                    // 才绑到 player 上的, 没绑 surface 视频渲染器就没有输出目标, rendered 恒为 0,
                    // 反过来又永远判不成 ready —— 形成"不绑定就不出帧、不出帧就不绑定"的死锁。
                    // 所以这里只按缓冲跨度先判 ready 开播绑 surface; 绑完若仍不出帧, 交给绑定后的
                    // 看门狗/心跳和起播出帧观察去判死重载, 不在绑定前卡出帧。
                    scope.launch {
                        val deadline = System.currentTimeMillis() + 10_000
                        var sawFrame = false
                        while (System.currentTimeMillis() < deadline) {
                            kotlinx.coroutines.delay(200)
                            val renderedNow = try {
                                (exo.videoDecoderCounters?.also { it.ensureUpdated() }?.renderedOutputBufferCount ?: 0L).toLong()
                            } catch (t: Throwable) { 0L }
                            if (renderedNow > 0L || lastFirstFrameAt > 0L) sawFrame = true
                            if (exo.bufferedPosition - exo.currentPosition >= 3000L) {
                                ready = true
                                break
                            }
                        }
                        // 到点已出过帧, 或缓冲略欠但已出帧, 都算起来; 纯缓冲不足交外层超时兜底
                        if (!ready && (sawFrame || exo.bufferedPosition - exo.currentPosition >= 1500L)) ready = true
                        onReadyChange(true)
                    }
                }
            }
            override fun onPlayerError(error: PlaybackException) {
                if (st.disposed) return  // 组合离开释放player触发的错误, 不处理
                errorTick++
                // 区分清单 404 与切片 404: 清单(.m3u8)取不到是源目录/签名失效; 切片取不到是单片
                // 瞬时抖动, 仍按普通重试/换候选处理, 不把它整路判成坏 HTTP、不清候选重取签名。
                val httpProbe = extractHttpError(error)
                val segment404 = httpProbe != null && httpProbe.responseCode == 404 && !httpProbe.isManifest
                val failedUrl = httpProbe?.url
                lastErrorIsBadHttp = error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS && !segment404
                // 坏 HTTP(403/4xx)与切片 404 都把该 URL 记坏冷却一轮: 404 虽是单片瞬时抖动, 但同
                // URL 再撞仍是 404, 轮换时跳过它, 不在死节点上反复重试耗满起流超时。整路是否下播
                // 另由 checkIfOffline 判定, 这里不清候选池、不重取签名。
                StreamHealth.markBad(failedUrl)
                val cause = error.cause?.let { " cause=${it.javaClass.simpleName}: ${it.message}" } ?: ""
                DiagLog.i("播放器错误: ${error.errorCodeName}(${error.errorCode}) ${error.message ?: ""}$cause, 第 $retryCount 次重试 url=${uriTail(httpProbe?.url)}")
                if (segment404) DiagLog.i("播放器错误: 切片 404(清单仍在), 按瞬时抖动换候选, 不判整路失效 url=${httpProbe?.url}")
                // 恢复中(正在转圈换地址): 这一路的失败只交回重载循环换下一路,
                // 不在这里弹提示、不在这里升格切源, 免得一轮几路地址各弹一次"失效"。
                if (recovering.get()) {
                    DiagLog.i("播放器错误: 恢复中, 交给重载循环换下一路")
                    return
                }
                // 网络不可达时既不重试也不切源: 断网时换节点、换台都拉不通, 只会把候选和重试
                // 次数耗光, 最后走成"地址可能失效"提示或无奈切走。只等网络恢复再换流。
                // 连接超时单列: 远端链路临时抖动, 先走候选轮换重试, 不与断网/坏源混判, 更不能直接报"地址可能失效"。
                val connectTimeout = error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
                val netErr = error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED || connectTimeout
                if (connectTimeout) DiagLog.i("播放器错误: 连接超时, 按链路抖动走重试/换候选")
                // ExoPlayer 的错误回调在主线程, 这里不能直接做几百毫秒的连通性探测。
                if (netErr && !SystemProbe.online(context, probe = false)) {
                    DiagLog.i("播放器错误: 网络不可达, 暂停重试等待网络恢复")
                    showToast("网络已断开，正在等待恢复")
                    if (netWaitBusy.compareAndSet(false, true)) {
                        scope.launch {
                            try {
                                var waited = 0L
                                var lastHint = 0L
                                var aliveNow = withContext(Dispatchers.IO) { SystemProbe.online(context) }
                                // 一直等到网络恢复, 不超时撒手、也不切备用源; 预览离开(disposed)就退出。
                                while (!st.disposed && !aliveNow) {
                                    kotlinx.coroutines.delay(1000L)
                                    waited += 1000L
                                    aliveNow = withContext(Dispatchers.IO) { SystemProbe.online(context) }
                                    if (waited - lastHint >= 15_000L) {
                                        lastHint = waited
                                        showToast("网络已断开，正在等待恢复")
                                    }
                                }
                                if (!st.disposed && aliveNow) {
                                    DiagLog.i("播放器错误: 网络已恢复, 重新加载 ${source.id}")
                                    reloadInPlace(source)
                                }
                            } finally {
                                netWaitBusy.set(false)
                            }
                        }
                    }
                    return
                }
                val p = exo
                // 先快速检测是否B站下播(下播就不重试)
                scope.launch {
                    val offline = withContext(Dispatchers.IO) { checkIfOffline(source, context) }
                    // 是否有旧源在播(player 还不是当前 exo)
                    val hasOld = player != null && player !== exo
                    // 解码器资源被回收(4006): 解码器实例被系统回收而非流内容解不了。先释放旧实例
                    // 整 player 重建一次, 不落到 1004 挂死; 重建后仍 4006 不再重 build, 走换源兜底。
                    val reclaim = error.errorCode == PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED
                    if (reclaim && !reclaimRebuild.get()) {
                        DiagLog.i("播放器错误: 解码器资源被回收(4006), 释放旧实例重建重试 url=${uriTail(httpProbe?.url)}")
                        reclaimRebuild.set(true)
                        pendingSoftwareRebuild.set(true)
                        restartSignal++
                        return@launch
                    }
                    // 运行时硬解失败(4003): 解码器初始化检查不出来, 出帧中途才挂。第一次先降软解
                    // 重建一次(选择器切到只挑 c2.android/OMX.google); 已在软解上仍失败再判死换源。
                    val decodeFail = error.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED
                    if (decodeFail && !forceSoftware.get()) {
                        DiagLog.i("播放器错误: 硬解运行时失败(4003), 降软解重建重试 url=${uriTail(httpProbe?.url)}")
                        forceSoftware.set(true)
                        pendingSoftwareRebuild.set(true)
                        restartSignal++
                        return@launch
                    }
                    // 解码器初始化失败/运行时检查失败/容器编码不被支持/软解后仍解码失败: 硬解(或软解)
                    // 起不来, 同一路流重试和看门狗重载都不会恢复(日志实测 rendered=0/buf=0 无限循环)。
                    // 直接按耗尽处理: 回退旧源或换备用源, 不再在这个源上重试。
                    val fatalDecoder = error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
                        error.errorCode == PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK ||
                        error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
                        decodeFail
                    if (fatalDecoder) {
                        // 容器/编码这台设备解不了: 把该 URL 记入冷却, 轮换/下次取流直接跳过, 不再白撞一轮。
                        StreamHealth.markBad(httpProbe?.url)
                    }
                    if (offline || retryCount >= 3 || fatalDecoder) {
                        // 重试耗尽的这一路如果正是当前在播的那一路, 不要直接判"地址可能失效":
                        // 路由器把盒子拉黑这类网络黑洞不会让系统掉 VALIDATED 位, 走不到断网分支,
                        // 这里进转圈恢复, 由它等网络回来并重新取签名地址。
                        val playingThisOne = player === exo && !hasOld
                        if (!offline && !fatalDecoder && playingThisOne) {
                            ready = true
                            DiagLog.i("播放器错误: 当前源连续失败, 进入转圈恢复")
                            reloadInPlace(source)
                            return@launch
                        }
                        // 下播或重试耗尽: 标记ready=true取消15s超时协程, 避免超时再触发一次onFallback
                        ready = true
                        // 失败回退/换源是状态交接: 清掉旧的看门狗嫌疑持有, 别让它挡住新一路的遮罩撤销。
                        suspectHeld.set(false)
                        if (hasOld && !oldSourceOffline()) {
                            // 切换源失败: 回退到旧源(本来就在播)
                            setLoading(false, "错误回退旧源")
                            playingSourceId?.let { onRevert(it) }
                            // 手动切到新源失败: 旧源健康与否都提示一句, 文案归新源。
                            showToast(failureToast(offline = offline, hasOld = true, oldLabel = currentPlayingName, decodeFail = fatalDecoder, httpRejected = lastErrorIsBadHttp))
                            onRevertFail()
                            onStatusRefresh()
                        } else {
                            // 当前源播不了, 或旧源也已下播: 下播则就近顺延下一个开播源, 非下播走备用源兜底。
                            // 旧源已下播时不能退回死路——退回后 player 绑死路, effect 走"已在播放"跳过不再重试。
                            setLoading(false, "错误换下一个可用源")
                            DiagLog.i("播放器错误: 当前源失败, 切换到下一个可用源(旧源已下播=${oldSourceOffline()})")
                            val target = pickNextLiveOrLeave(source?.id, offline || oldSourceOffline())
                            if (target != null) showToast(failureToast(offline = offline || oldSourceOffline(), hasOld = false, fallbackLabel = target, decodeFail = fatalDecoder, httpRejected = lastErrorIsBadHttp))
                        }
                        suppressSwitchToast = false
                        return@launch
                    }
                    // 网络卡顿: 同实例重试, 循环换到下一路候选 CDN/编码(不消耗原地重载的候选池);
                    // 候选池为空时才用原流。
                    retryCount++
                    val attempt = retryCount
                    kotlinx.coroutines.delay(1500L * attempt)
                    val nextUrl = streamCache[source.url ?: ""]?.cycleNext(exclude = failedUrl)
                    if (nextUrl == null) {
                        DiagLog.i("直播预览: 错误重试无健康候选, 交回重载/兜底 id=${source.id}")
                    } else {
                        DiagLog.i("直播预览: 错误重试换候选 id=${source.id} file=${uriTail(nextUrl)}")
                        // 坏 HTTP 标记跨候选轮换保留: 这一轮起流遇到的是 403/节点拒绝, 同批签名/节点
                        // 往往整批被拒, 换候选后仍应按"整批坏 HTTP"定性——超时/兜底提示走"暂时无法
                        // 播放"而不是误报"地址可能失效", 并在首起播耗尽时清池重取签名。新一路再报错
                        // 时由 onPlayerError 按当次错误重新归类; 新源入口已在 effect 入口清过。
                        // 换到健康候选: 给新一路独立冷启动预算, 总时长封顶; 首路死路不再吃光窗口。
                        streamDeadline.set(
                            minOf(System.currentTimeMillis() + ROUTE_TIMEOUT_MS, startMs + TOTAL_CAP_MS)
                        )
                        val nextHls = buildLiveMediaSource(nextUrl, source.isBilibiliStream, context, loadBytes)
                        currentExpiresAt = parseExpires(nextUrl)
                        runCatching {
                            p.setMediaSource(nextHls)
                            p.prepare()
                        }
                    }
                }
            }
        }
        DiagLog.i("直播预览: 开始起流 id=${source.id} file=${uriTail(streamUrl)}")
        exo.addListener(readyListener!!)
        exo.setMediaSource(hls)
        exo.prepare()
        // 所有情况都静音缓冲，READY且对齐后再绑定surface开播
        exo.playWhenReady = false

        // 等待新流READY且缓冲够(至少3秒)
        val waitStart = System.currentTimeMillis()
        var lastProbe = 0L
        // 单路空转计时: 某路长时间拿不到字节/轨/帧就顺延下一条候选, 不再把整段预算耗在死节点上。
        var stallRouteStart = System.currentTimeMillis()
        withContext(Dispatchers.Main) {
            while (!ready && System.currentTimeMillis() < streamDeadline.get()) {
                kotlinx.coroutines.delay(200)
                val nowP = System.currentTimeMillis()
                // 每拍读数: 缓冲位置/选中轨/已渲染帧(2s 诊断块复用同一组值)。
                val renderedP = try {
                    (exo.videoDecoderCounters?.also { it.ensureUpdated() }?.renderedOutputBufferCount ?: 0L).toLong()
                } catch (t: Throwable) { 0L }
                val (vTrack, aTrack) = try {
                    var v = 0; var a = 0
                    exo.currentTracks.groups.forEach { g ->
                        for (i in 0 until g.length) {
                            if (g.isTrackSelected(i)) {
                                when (g.type) {
                                    androidx.media3.common.C.TRACK_TYPE_VIDEO -> v++
                                    androidx.media3.common.C.TRACK_TYPE_AUDIO -> a++
                                }
                            }
                        }
                    }
                    v to a
                } catch (t: Throwable) { 0 to 0 }
                // 空转: 无缓冲位置、无选中轨、无已渲染帧。HLS 清单/首分片再慢也会在窗口内给出选中轨,
                // 三条全零说明节点只接受了握手却不拉流(黑洞), 别等满整段超时。
                val stalled = exo.bufferedPosition <= 0L && renderedP == 0L && (vTrack + aTrack) == 0
                val curUrl = streamUrl
                if (stalled && curUrl != null && nowP - stallRouteStart >= ROUTE_STALL_MS) {
                    val nextUrl = cands?.cycleNext(exclude = curUrl)
                    if (nextUrl != null) {
                        StreamHealth.markBad(curUrl)
                        DiagLog.i("直播预览: 单路空转 ${ROUTE_STALL_MS / 1000}s 无字节/轨/帧, 顺延候选 id=${source.id} file=${uriTail(nextUrl)}")
                        val nextHls = buildLiveMediaSource(nextUrl, source.isBilibiliStream, context, loadBytes)
                        loadBytes.set(0L); hbLastBytes = -1L; hbLastBytesAt = 0L
                        runCatching { exo.setMediaSource(nextHls); exo.prepare() }
                        currentExpiresAt = parseExpires(nextUrl)
                        streamUrl = nextUrl
                        streamDeadline.set(minOf(nowP + ROUTE_TIMEOUT_MS, startMs + TOTAL_CAP_MS))
                        stallRouteStart = nowP
                    }
                }
                // 每 2s 记一行起流等待读数: 区分一直 BUFFERING(网络拉不到)、IDLE(源/解码)、READY 但没出帧
                if (nowP - lastProbe >= 2000L) {
                    lastProbe = nowP
                    DiagLog.i(
                        "直播预览: 起流等待 id=${source.id} ${playerStateName(exo.playbackState)} " +
                            "loading=${exo.isLoading} pct=${exo.bufferedPercentage} pos=${exo.currentPosition} buf=${exo.bufferedPosition} " +
                            "span=${exo.bufferedPosition - exo.currentPosition} v=$vTrack a=$aTrack rendered=$renderedP"
                    )
                }
            }
        }

        if (ready) {
            firstRunBadAttempts = 0
            lastErrorIsBadHttp = false
            // 新流就绪: 放开心跳兜底判死。此前未就绪期由起流超时/首帧观察兜底, 心跳不抢重载。
            st.ready = true
            DiagLog.i(
                "直播预览: 就绪 id=${source.id} 耗时=${System.currentTimeMillis() - waitStart}ms " +
                    "state=${exo.playbackState} pos=${exo.currentPosition} buf=${exo.bufferedPosition} " +
                    "span=${exo.bufferedPosition - exo.currentPosition}",
            )
            // 加载完了人却已经不在前台(去了别的应用): 不开播, 直接丢弃。以前这里照常
            // playWhenReady=true, 后果就是"直播从零加载时进了别的 app, 声音还在响"。
            if (st.paused || !lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                DiagLog.i("预览: 加载完成时已不在前台, 丢弃 id=${source.id}")
                setLoading(false, "不在前台丢弃")
                exo.removeListener(readyListener!!)
                exo.release()
                return@LaunchedEffect
            }
            // 新流已对齐：释放旧player，绑定新player后开播
            val old = player
            val oldName = currentPlayingName
            // 先摘掉旧 listener, 否则 release() 会触发旧 listener 的 onPlayerError,
            // 旧闭包还拿着旧 source/retryCount/hls, 会误调 onFallback/onRevert
            playerListenerRef.value?.let { old?.removeListener(it) }
            playerListenerRef.value = readyListener!!
            // 旧 player 必须在绑新 surface 前释放: 这台 TCL 的硬解实例有限, 两个 player 同时
            // 存活(旧的只是 playWhenReady=false)会占住解码器, 新源直接 DECODER_INIT_FAILED /
            // FAILED_RUNTIME_CHECK, 一帧都出不来。曾试过"旧 player 留到新流首帧再放", 结果
            // 就是切源起不来。无缝画面要靠解码器自己保留最后一帧, 不能靠并存两个 player。
            if (old != null) {
                DiagLog.i("直播预览: 切源释放旧播放器 并存=${System.currentTimeMillis() - switchEnteredAt}ms 旧=$oldName 新=${source.id}")
            }
            // 白幕就在这一刻拉: 新流已经 READY, 下一步就要摘旧 player、换表面。
            // 再早就是用户一点卡就铺白 —— 取流、探速、prepare 那段屏幕上明明还有旧画面,
            // 提前白只会让人干等一块白; 再晚就来不及盖住换表面那一下。
            // 首次起流(old == null)不铺: 那时屏幕上没有"要被替换的画面", 白幕纯属多余。
            // await 到全白再往下走, 保证真正切换的瞬间一定是不透明的。
            if (old != null && !idleWallpaper) {
                // 每轮切源重新开闸: 上一轮的淡出已经结束, 这一轮的白幕要能再次退。
                veilDismissStarted.set(false)
                runCatching { veil.animateTo(1f, tween(veilInMs)) }.onFailure { veil.snapTo(1f) }
            }
            old?.release()
            player = exo
            // 切源间隙翻到 TextureView: 新 TV 空纹理透明, 透出下层壁纸, 不让 SurfaceView 独立层
            // 在旧帧释放到新首帧之间填黑; 间隙垫图层一并隐藏。表面绑定交给下方 player/renderView
            // effect 跟着重建后的视图走; 首帧出画后 transientTexture 复位, 视图翻回 SurfaceView 直出。
            // 白幕在的这条路上(用户选了 SV)不用翻: 中间那段已经被白盖死了, 翻了反而在首帧回调里
            // 要把视图从 TV 重建回 SV, 新建的 SV 是空的, 白幕淡出那 240ms 恰好把它露出来 ——
            // 看到的就是"淡出时冒出模糊图标"。同一个 SV 从头用到尾, release 后清空也只是白幕后面的事。
            transientTexture = !AerialSettings.surfaceViewRender
            // 间隙就提前解码新源垫片(存 pending, 不盖当前), 首帧后提交; 翻回 SV 下层已有垫图。
            preloadPoster(source.id)
            // 新的一路从零开始算首帧; TextureView 通路此时仍挂着上一路末帧(不隐藏视频层)。
            frameShown = false
            pendingAspect = 0f
            // 跳到直播边缘(缓冲末尾), 避免音视频从不同位置开始导致画面超前声音
            // 同样别贴死在缓冲末尾, 留 2 秒垫子, 否则起播瞬间就再饿一次
            exo.seekTo(
                (exo.bufferedPosition - RECOVER_SEEK_BACK_MS)
                    .coerceAtLeast(exo.currentPosition.coerceAtLeast(0L))
            )
            exo.playWhenReady = true
            onActuallyPlayingChange(true)
            currentPlayingName = source.name
            playingSourceId = source.id
            // 新源真正开播: 退出待机态, 清空已试候选, 下次再下播重新就近挑。
            if (idleWallpaper) { idleWallpaper = false; onIdleChange(false) }
            triedIds.value = emptySet()
            currentExpiresAt = parseExpires(streamUrl ?: "")
            onSwitched(source.id)
            // 切换成功提示(有旧源才提示; 看门狗触发的切换不弹这个, 只留"卡顿严重"那条)
            if (oldName != null && oldName != source.name && !suppressSwitchToast) {
                showToast("已经从「$oldName」切换至「${source.name}」")
            }
            suppressSwitchToast = false
            // 绑定后出帧观察: surface 已经挂上, 给一小段窗口看是否真出帧。仍一帧不出说明这路
            // 解码/渲染失败, 不等看门狗慢轮询, 直接交原地重载换下一路(签名过期/坏节点也走这条)。
            scope.launch {
                val frameDeadline = System.currentTimeMillis() + FIRST_FRAME_WATCH_MS
                val baseRendered = try {
                    (exo.videoDecoderCounters?.also { it.ensureUpdated() }?.renderedOutputBufferCount ?: 0L).toLong()
                } catch (t: Throwable) { 0L }
                while (System.currentTimeMillis() < frameDeadline) {
                    kotlinx.coroutines.delay(500)
                    if (st.disposed || playingSourceId != source.id) return@launch
                    val nowRendered = try {
                        (exo.videoDecoderCounters?.also { it.ensureUpdated() }?.renderedOutputBufferCount ?: 0L).toLong()
                    } catch (t: Throwable) { baseRendered }
                    if (nowRendered > baseRendered || lastFirstFrameAt > 0L) return@launch
                }
                if (st.disposed || playingSourceId != source.id) return@launch
                DiagLog.event("直播预览: ${source.id} 绑定后 ${FIRST_FRAME_WATCH_MS / 1000}s 仍未出帧, 判解码失败重载")
                reloadInPlace(source)
            }
            // 卡顿探测: 关掉看门狗也照样跑 —— 关掉的是"卡了就自动换源", 不是"卡死了也不管"。
            // 关时只看真冻住(frozenOnly), 触发后走 handleStall 的救场流程(查开播/下播 → 重载或换源)。
            startWatchdog(exo, source.id, null)
        } else {
            // 新流超时未就绪
            DiagLog.event("直播预览: 新流未就绪")
            withContext(Dispatchers.IO) { probeLiveLink(streamUrl) }
            exo.removeListener(readyListener!!)
            exo.release()
            if (player != null) {
                // 切换源失败: 回退到旧源(本来就在播), 把刚才停下的声音放回来
                transientTexture = false
                player?.playWhenReady = true
                suspectHeld.set(false)
                setLoading(false, "未就绪回退旧源")
                val offline = withContext(Dispatchers.IO) { checkIfOffline(source, context) }
                playingSourceId?.let { onRevert(it) }
                // 手动切到新源未就绪失败: 旧源健康与否都提示一句, 文案归新源。
                showToast(failureToast(offline = offline, hasOld = true, oldLabel = currentPlayingName))
                onRevertFail()
            } else {
                // 开机首次加载超时：持续重试直到成功
                firstRunBadAttempts++
                if (lastErrorIsBadHttp) {
                    // 坏 HTTP 状态: 同批签名/节点多半整批被拒, 第一路就清缓存重拉, 不空试剩余旧地址。
                    val pool = streamCache[cacheKey]
                    val nowSec = System.currentTimeMillis() / 1000L
                    val total = pool?.items?.size ?: 0
                    val healthy = pool?.items?.count { !StreamHealth.cooling(it.url) && !it.expired(nowSec) } ?: 0
                    DiagLog.i("直播预览: 坏HTTP清池前 池内=$total 健康=$healthy 冷却/过期=${total - healthy}")
                    streamCache.remove(cacheKey)
                    firstRunBadAttempts = 0
                    DiagLog.event("直播预览: 首起播遇坏 HTTP 状态, 清旧候选重新取流")
                } else if (firstRunBadAttempts >= RELOAD_REFETCH_AFTER_BAD) {
                    // 连续两路都起不来: 这组旧签名/节点整体不可用, 清掉缓存候选, 下一轮重拉 playinfo
                    streamCache.remove(cacheKey)
                    firstRunBadAttempts = 0
                    DiagLog.event("直播预览: 首起播连续 $RELOAD_REFETCH_AFTER_BAD 路未就绪, 清旧候选重新取流")
                }
                setLoading(true, "首起播重试")
                showToast("正在加载直播…")
                kotlinx.coroutines.delay(2000)
                restartSignal++
            }
            suppressSwitchToast = false
            return@LaunchedEffect
        }
        setLoading(false, "起流成功")
        suspectHeld.set(false)
        } finally {
            // 协程被取消(快速切源)时, 释放未被采用的 player
            if (player !== exo) {
                readyListener?.let { exo.removeListener(it) }
                exo.release()
            }
        }
    }

    // 待机唤醒: 轮询把开播状态刷进列表后, 就近挑一路刚开播的源自动切过去; 仍全灭就继续待机。
    val sourcesSnapshot = sourcesNow().joinToString(",") { "${it.id}=${it.liveStatus}" }
    LaunchedEffect(idleWallpaper, sourcesSnapshot) {
        if (!idleWallpaper) return@LaunchedEffect
        // 待机期间重新评估全部源: 上一轮死候选重新开播也应能被选中, 不沿用旧排除集。
        val next = nearestLive(exclude = emptySet())
        if (next != null) {
            DiagLog.event("直播预览: 待机唤醒, 就近切到 ${next.id}")
            wakeFromIdle(next)
            showToast("「${next.name}」已开播")
        }
    }

    // 当前源被后台轮询确认下播(liveStatus==2)时主动顺延/待机: 不能只等错误/超时救场才处理 ——
    // 已下播的源常卡在缓冲假播放, 看门狗/心跳按位置波动判成活着, 永远不触发救场, 就一直挂在加载态。
    // 这里复用救场同一条顺延链路: 就近挑开播源, 一路都挑不到再进全灭待机壁纸。
    val offlineWatchId = source?.id
    LaunchedEffect(offlineWatchId, sourcesSnapshot) {
        if (idleWallpaper || offlineWatchId == null) return@LaunchedEffect
        if (st.disposed || st.paused || !st.ready || player == null) return@LaunchedEffect
        if (reloadBusy.get() || recovering.get() || suspectHeld.get() || netWaitBusy.get() || renewBusy.get()) return@LaunchedEffect
        val cur = sourcesNow().firstOrNull { it.id == offlineWatchId } ?: return@LaunchedEffect
        if (cur.liveStatus != 2) return@LaunchedEffect
        DiagLog.i("直播预览: 当前源轮询下播, 主动顺延/待机 id=${cur.id}")
        val next = pickNextLiveOrLeave(cur.id, true)
        if (next != null) showToast("「${cur.name}」已下播，请观看「$next」")
    }

    // 垫图只跟"当前画面所属的源"走: posterId 在首帧渲染后才切到新源, 所以点别的卡片时
    // 垫图不会先变成新源(那时用户看的还是旧源), 留边不会露出别的台的图标。
    LaunchedEffect(posterId) {
        posterId?.let { loadPoster(it) }
    }

    // 切源间隙: 新源模糊垫片垫底。落定段 preloadPoster 已提前解码到 pendingPoster;
    // 还没备好时这里现解码兜底; 首起播/回退/出画后垫片不显示(透出壁纸)。
    LaunchedEffect(source?.id, transientTexture) {
        val id = source?.id
        if (transientTexture && id != null && pendingPosterId != id) {
            val soft = decodePoster(id)
            if (!st.disposed) {
                pendingPoster = soft?.asImageBitmap()
                pendingPosterId = id
            }
        }
    }

    // 首次进预览(还没有播放器)不铺垫图: 起流那几秒留边处透出下层壁纸, 垫图只用于运行中切换直播的间隙垫底。
    // 切源间隙保留上一路旧垫图(不清 null), 新源垫图在首帧渲染后才随 posterId 切换。

    // TextureView 通路抓帧: 起播后定时把当前纹理缩成小图存盘, 作为这一路的真实画面垫图,
    // 同时供手机端 live-frame 取快照。SurfaceView 是独立硬件层, 应用侧取不到位图, 这条不跑。
    LaunchedEffect(player, renderView, posterId) {
        if (renderView !is TextureView || player == null) return@LaunchedEffect
        kotlinx.coroutines.delay(1_500)
        while (true) {
            val tv = renderView as? TextureView ?: break
            val id = posterId ?: break
            if (st.disposed) break
            if (!st.paused && tv.width > 0 && tv.height > 0 && tv.isAvailable) {
                val shot = runCatching { tv.getBitmap(480, 270) }.getOrNull()
                if (shot != null) {
                    // 落盘存清晰帧(手机端 live-frame 快照要看得清), 当垫图用的另做一张模糊的:
                    // 垫图按 cover 铺满整屏, 竖屏源 contain 留下的左右两条露的就是它, 不模糊会像拼接。
                    val soft = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        runCatching { app.orchard.tv.apps.LiveAvatar.saveFrame(context, id, shot) }
                        runCatching { app.orchard.tv.wallpaper.Images.frost(shot) }.getOrNull()
                    }
                    // 春晚几小时长播: 抓帧 bitmap 用完即回收, 别让 30s 一张的小图堆到原生内存。
                    // saveFrame 不回收入参、frost 内部也只取缩放副本, shot 到此不再被引用。
                    runCatching { if (!shot.isRecycled) shot.recycle() }
                    if (soft != null && posterId == id && !st.disposed) blurFrame = soft.asImageBitmap()
                }
            }
            kotlinx.coroutines.delay(30_000)
        }
    }

    // 兜底: 冷/热启动后偶尔出现"焦点就在直播卡上、预览却不起播", 非要按一下方向键让焦点重落
    // 才加载(#49)。这里每 3 秒自己看一眼: 人在前台、该播、却没有播放器, 就自己重来一次,
    // 不等焦点变化。正在加载、正在重载、已暂停、全灭待机四种状态都跳过, 不和正常流程抢。
    LaunchedEffect(source?.id) {
        while (true) {
            kotlinx.coroutines.delay(3_000)
            val s = source ?: continue
            if (st.disposed || st.paused || st.loading || reloadBusy.get() || idleWallpaper) continue
            if (!lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) continue
            if (player == null && BootVeil.revealed) {
                DiagLog.i("预览兜底: ${s.id} 无播放器, 自动重来")
                restartSignal++
            }
        }
    }

    // 心跳兜底: 与看门狗所在的 scope 分开跑, 看门狗协程万一被取消/停摆, 这条独立轮询还能
    // 发现播放器无进展并交给同一条救场链路。节奏比看门狗慢(5s 一 tick), 连续 3 个 tick 无新帧
    // 且位置不动(或一直 IDLE)才判死, 避开缓冲抖动。重载/恢复/等待网络期间全部跳过, 不抢流程。
    LaunchedEffect(source?.id) {
        hbLastPos = -1L; hbLastRendered = -1L; hbLastBuf = -1L; hbDeadTicks = 0; hbNoFrameTicks = 0
        while (true) {
            kotlinx.coroutines.delay(HEARTBEAT_INTERVAL_MS)
            val s = source ?: continue
            if (st.disposed || st.paused || idleWallpaper) continue
            if (!lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) continue
            val p = player ?: continue
            if (playingSourceId != s.id) continue
            if (reloadBusy.get() || recovering.get() || stallBusy.get() || netWaitBusy.get() || !st.ready) continue
            if (!BootVeil.revealed) continue
            // 签名临近到期: 主动重拉换新签名地址, 不等服务端 403 断流; 续签进行中跳过本轮。
            if (renewBusy.get()) continue
            val nowSec = System.currentTimeMillis() / 1000L
            if (currentExpiresAt > 0L && nowSec > currentExpiresAt - SIGN_EXPIRE_MARGIN_SEC) {
                DiagLog.i("直播预览: 签名临近到期, 主动续签 id=${s.id} 剩余=${currentExpiresAt - nowSec}s")
                renewSignature(s)
                continue
            }
            var idle = false
            var posDelta = 1000L
            var bufDelta = 1000L
            var rendDelta = 0L
            var readOk = true
            try {
                val c = p.videoDecoderCounters
                c?.ensureUpdated()
                val rendered = (c?.renderedOutputBufferCount ?: 0L).toLong()
                val pos = p.currentPosition
                val buf = p.bufferedPosition
                idle = p.playbackState == Player.STATE_IDLE || p.playbackState == Player.STATE_ENDED
                // 首轮哨兵是 -1; 不能用 < 0 判断 —— 挂死负漂时位置/缓冲本身为负, < 0 恒真会把增量
                // 错当成默认 1000, 负漂检测失效。
                posDelta = if (hbLastPos == -1L) 1000L else pos - hbLastPos
                bufDelta = if (hbLastBuf == -1L) 1000L else buf - hbLastBuf
                rendDelta = if (hbLastRendered < 0) 0L else rendered - hbLastRendered
                hbLastPos = pos
                hbLastBuf = buf
                hbLastRendered = rendered
            } catch (t: Throwable) { readOk = false }
            if (!readOk) continue
            // 位置/缓冲回退(换流对齐跳变)不是卡死。伴随新帧的回跳才算健康, 重置死计数;
            // 零出帧却持续负漂是挂死形态, 不清零死计数, 也不跳过, 继续落到下方 dead 判定累计。
            val hbFallback = posDelta < 0L || bufDelta < 0L
            if (hbFallback && rendDelta > 0L) { hbDeadTicks = 0; hbNoFrameTicks = 0 }
            hbNoFrameTicks = if (rendDelta > 0L) 0 else hbNoFrameTicks + 1
            // 一直缓冲(isLoading)但位置不走、不出帧, 是"空缓冲干等"的静默挂死; 回 READY 吐的
            // 残留帧位置并没走, 不能用来解锁判死(与看门狗/累计兜底同口径)。位置在挂住时会半速假走,
            // 必须同时看到零出帧才算停滞。缓冲微涨不豁免: 拉得到切片不等于画面在播。
            // 零出帧通道不要求位置完全不动: 渲染帧连续多轮不涨, 即解码器挂住, 位置假走不算活着。
            val dead = idle || (posDelta < HEARTBEAT_POS_MIN_MS && rendDelta == 0L) ||
                hbNoFrameTicks >= HEARTBEAT_NOFRAME_TICKS
            if (dead) {
                hbDeadTicks++
                DiagLog.i("直播预览: 心跳无进展 tick=$hbDeadTicks noFrame=$hbNoFrameTicks state=${p.playbackState} pos=$posDelta buf=$bufDelta rendered=$rendDelta")
                if (hbDeadTicks >= HEARTBEAT_DEAD_TICKS || hbNoFrameTicks >= HEARTBEAT_NOFRAME_TICKS) {
                    hbDeadTicks = 0
                    hbNoFrameTicks = 0
                    DiagLog.i("直播预览: 心跳兜底判定静默挂死 id=${playingSourceId ?: s.id}, 触发救场")
                    onJankHandler(playingSourceId ?: s.id)
                }
            } else {
                hbDeadTicks = 0
                hbNoFrameTicks = 0
                // 健康轮周期性快照: 距直播边缘偏移/缓冲余量/协议, 供离线量化端到端滞后构成(只打点, 不参与判死)。
                try {
                    val lo = p.currentLiveOffset
                    val loText = if (lo == androidx.media3.common.C.TIME_UNSET) "n/a" else "${lo}ms"
                    val span = p.bufferedPosition - p.currentPosition
                    val rawUri = p.currentMediaItem?.localConfiguration?.uri?.toString() ?: ""
                    // 只取 host+path 末段, 截断签名 query, 便于核对真实协议与节点
                    val shortUri = uriTail(rawUri)
                    val proto = when {
                        shortUri.contains("m3u8", true) -> "hls"
                        shortUri.contains("flv", true) -> "flv"
                        shortUri.contains("mp4", true) -> "fmp4"
                        else -> "?"
                    }
                    val rendered = try {
                        (p.videoDecoderCounters?.also { it.ensureUpdated() }?.renderedOutputBufferCount ?: 0L).toLong()
                    } catch (t: Throwable) { 0L }
                    // 累计字节按本轮间隔折算瞬时下载速率(kbps): 首轮/间隔异常/回退重置记 -1, 不参与判死。
                    // 注意这是"这一拍实际拉了多少字节", 不是视频编码码率 —— HLS 会预取分片, 5 秒里
                    // 拖回 700KB 很常见, 折算出来会明显高于 origin_bitrate。判断画质要看 origin_bitrate
                    // 与 qn, 不要拿这个数当码率; 它只用来判断"这一路到底有没有在数据流通"。
                    val nowMs = System.currentTimeMillis()
                    val curBytes = loadBytes.get()
                    val delta = curBytes - hbLastBytes
                    val downKbps = if (hbLastBytes < 0 || nowMs - hbLastBytesAt <= 0 || delta < 0) -1L
                        else ((delta * 8000.0 / (nowMs - hbLastBytesAt)).toLong())
                    hbLastBytes = curBytes
                    hbLastBytesAt = nowMs
                    DiagLog.i("直播预览: 心跳快照 id=${s.id} liveOffset=$loText span=${span}ms live=${p.isCurrentMediaItemLive} proto=$proto file=$shortUri rendered=$rendered bytes=$curBytes 下载速率Kbps=$downKbps " +
                        "loading=${st.loading} suspect=${suspectHeld.get()} reload=${reloadBusy.get()} recovering=${recovering.get()} " +
                        "stall=${stallBusy.get()} netWait=${netWaitBusy.get()} isLoading=${p.isLoading}")
                } catch (t: Throwable) { }
                // 残留兜底: 本轮已有实质进展(位置在走/解码器在出帧), 遮罩却还挂着, 多半是撤销回调
                // 被守卫条件漏掉的残留。重载/恢复/救场/等网络等真忙态在心跳入口就已跳过; 能走到
                // 这里说明流是健康的, 看门狗嫌疑只是临时标记, 连续出帧足以解除, 不再让它顶住撤图。
                if (st.loading) {
                    if (suspectHeld.get()) {
                        DiagLog.i("直播预览: 健康出帧解除嫌疑持有, 撤残留遮罩 id=${s.id}")
                        suspectHeld.set(false)
                    }
                    setLoading(false, "心跳出帧残留兜底")
                }
            }
        }
    }

    DisposableEffect(Unit) {
        // HOME回弹(onPause后立刻onResume, 没走onStop)不暂停player: 延迟300ms暂停, onResume则取消
        var pauseJob: kotlinx.coroutines.Job? = null
        val obs = LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_PAUSE -> {
                    st.paused = true
                    pausedUi = true
                    // 延迟暂停: 如果300ms内onResume来了(只是HOME回弹), 不暂停
                    pauseJob?.cancel()
                    pauseJob = scope.launch {
                        kotlinx.coroutines.delay(300)
                        player?.playWhenReady = false
                    }
                }
                Lifecycle.Event.ON_RESUME -> {
                    // HOME回弹回来了: 取消延迟暂停, 恢复播放
                    pauseJob?.cancel()
                    st.paused = false
                    pausedUi = false
                    if (player?.playbackState == androidx.media3.common.Player.STATE_READY) {
                        player?.playWhenReady = true
                    }
                }
                Lifecycle.Event.ON_STOP -> {
                    // 真正进入其他app: 立即销毁, 连同还在加载的那条协程(它一取消就会释放手里的 player)
                    DiagLog.i("预览 ON_STOP id=${playingSourceId ?: source?.id}")
                    stopTick++
                    pausedUi = true
                    pauseJob?.cancel()
                    watchdogRef.value?.stop()
                    cancelStallWatch()
                    cancelVeilDelay()
                    playerListenerRef.value?.let { player?.removeListener(it) }
                    player?.release()
                    player = null
                    currentExpiresAt = -1L
                    setLoading(false, "ON_STOP 离台")
                    onActuallyPlayingChange(false)
                }
                Lifecycle.Event.ON_START -> {
                    // 从其他app回到桌面: 播放器已销毁, 重新加载
                    DiagLog.i("预览 ON_START id=${playingSourceId ?: source?.id}")
                    st.paused = false
                    pausedUi = false
                    setLoading(true, "ON_START 回前台")
                    restartSignal++
                }
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose {
            DiagLog.i("预览销毁 dispose id=${playingSourceId ?: source?.id} player=${if (player != null) "已绑定" else "无"}")
            st.disposed = true
            // 预览销毁(切到非直播卡片/退出直播)时把加载图收掉, 别留在屏幕上
            onLoadingChange(false)
            onActuallyPlayingChange(false)
            LiveStreamShare.clear()
            lifecycleOwner.lifecycle.removeObserver(obs)
            watchdogRef.value?.stop()
            cancelStallWatch()
            cancelVeilDelay()
            scope.cancel()
            val p = player; player = null
            playerListenerRef.value?.let { p?.removeListener(it) }
            playerListenerRef.value = null
            p?.release()
            blurFrame = null
            posterId = null
            pendingPoster = null; pendingPosterId = null
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        // 模糊垫片: 裁剪铺满设备比例, 垫在 contain 留边的直播视频下方。
        // 间隙垫底用新源模糊垫片(pendingPoster), 出画后用当前源垫片(blurFrame); 待机态透明透壁纸。
        val backPoster = if (transientTexture) pendingPoster else blurFrame
        backPoster?.let {
            Image(
                bitmap = it,
                contentDescription = null,
                modifier = Modifier.fillMaxSize().alpha(if (idleWallpaper) 0f else 1f),
                contentScale = ContentScale.Crop,
            )
        }
        // 有效渲染通路: 偏好 SurfaceView, 切源间隙临时翻 TextureView(空纹理透垫图, 不填黑)。
        val useTexture = !AerialSettings.surfaceViewRender || transientTexture
        // 全灭待机直接摘掉视频层: SurfaceView 是独立硬件层, Compose alpha 不清表面旧帧, 播放器
        // release 后末帧仍留在表面上盖住壁纸; 待机 player 已为空, 摘掉视图透出下层壁纸, 唤醒后
        // 重建视图、重新绑表面起流。
        if (!idleWallpaper) {
        AndroidView(
            // 首帧前用 alpha 透明: 视图必须保持 VISIBLE, 独立表面才有效、硬解才有输出落点;
            // 置 INVISIBLE 会销毁表面导致有音无画(5.88 回归)。TextureView 保留旧末帧。
            modifier = Modifier.fillMaxSize().alpha(
                if ((!frameShown && !useTexture)) 0f else 1f
            ),
            factory = { ctx ->
                val frame = AspectRatioFrameLayout(ctx).apply {
                    resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                }
                // 默认 SurfaceView: 独立视频层硬件直出, 画面更锐(对齐 BT/官方 PlayerView)。
                // 兜底 TextureView: 个别 Amlogic 切源黑屏时回退; 切源间隙临时也走它(空纹理透垫图)。
                val view = if (useTexture) {
                    TextureView(ctx)
                } else {
                    SurfaceView(ctx)
                }.apply {
                    isFocusable = false
                    isFocusableInTouchMode = false
                }
                renderView = view
                frame.addView(view, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT))
                frame
            },
            update = { frame ->
                // 偏好或切源临时通路变化: 当前子视图类型与所选不符则重建, renderView 变化触发下方重新绑定。
                val child = frame.getChildAt(0)
                if (child != null && useTexture != (child is TextureView)) {
                    frame.removeView(child)
                    val v = if (useTexture) TextureView(context) else SurfaceView(context)
                    v.isFocusable = false
                    v.isFocusableInTouchMode = false
                    frame.addView(v, FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT))
                    renderView = v
                }
                // 比例未知(首帧前)保持铺满; 出尺寸后交给标准视图按比例 contain 收敛。
                // 注意: 不在这里改子视图 visibility —— SurfaceView 置 INVISIBLE 会挂起独立表面,
                // 硬解失去输出落点造成有音无画; 首帧前的透明统一由上面的 alpha 控制。
                if (videoAspect > 0f) frame.setAspectRatio(videoAspect)
            },
            onRelease = { renderView = null },
        )
        }
        // player 或渲染视图变化时重新绑定
        LaunchedEffect(player, renderView) {
            val p = player; val v = renderView
            if (p != null && v != null) {
                DiagLog.i("直播预览: 渲染视图=${if (v is SurfaceView) "SurfaceView" else "TextureView"}")
                when (v) {
                    is SurfaceView -> p.setVideoSurfaceView(v)
                    is TextureView -> p.setVideoTextureView(v)
                }
                if (p.playbackState == Player.STATE_IDLE) p.prepare()
                p.playWhenReady = true
                // 切源落定段已同步接过表面并记过时刻, 这里不覆盖; 首起播 renderView 后建才由本 effect 记。
                if (bindSurfaceAt == 0L) bindSurfaceAt = System.currentTimeMillis()
            }
        }
        // 切源白幕: 只服务 SurfaceView 通路。SV 是独立硬件层, 换表面那一刻旧帧必然丢, 中间那段
        // 黑屏/透壁纸只能靠一层不透明的白盖住; TextureView 在同一层里软件合成, 旧末帧一直留到新帧,
        // 过渡本身是连的, 再盖一块白就是多余的一闪。所以按用户选的渲染通路判断, 不看间隙临时通路。
        // 位置在播放器之上; 加载指示是顶部条胶囊, 不在本组件层内。
        if (AerialSettings.surfaceViewRender && veil.value > 0.001f) {
            Box(
                Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = veil.value },
            ) {
                // 底图优先级: 封面模式取新源房间封面原图(取不到退回烤图), 默认模式直接用烤图; 封面不做压暗/模糊处理, 直接铺满。
                val frame = when (AerialSettings.effectiveTransitionMode) {
                    AerialSettings.TransitionMode.Cover -> coverFrame ?: splashFrame
                    AerialSettings.TransitionMode.Default -> splashFrame
                }
                if (frame != null) {
                    Image(frame, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                } else {
                    Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color(0xFF000000)))
                }
            }
        }
        // 弹幕叠加层: 接 B 站直播弹幕, 叠在视频层之上; 开关/档位/屏蔽走 AerialSettings。
        // active 跟播放器生命周期(存在/非待机/有源/非暂停), ready 跟画面就绪(出帧/非加载), 弹幕与播放器深度绑定。
        val dmActive = player != null && !idleWallpaper && source != null && !pausedUi
        DanmakuOverlay(
            source?.url,
            active = dmActive,
            ready = frameShown && !st.loading,
        )
        // 加载指示在顶部条胶囊(DmControlBar 的 LoadingPill), 不在本组件层内画。
        // 回退提示(和全局提示同款: 从屏底滑上来, 消失时滑下去)
        st.toastMessage?.let {
            // key 用 toastTick 而不是文案：即使文案相同(连续两条相同提示)也重置 4s 倒计时
            LaunchedEffect(toastTick) {
                kotlinx.coroutines.delay(4000)
                st.toastMessage = null
            }
        }
        GlassToast(
            message = st.toastMessage,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
}

private suspend fun resolveCandidates(source: LiveSource, context: android.content.Context): List<String> = withContext(Dispatchers.IO) {
    val raw = try {
        when {
            source.url.endsWith(".m3u8") -> listOf(source.url)
            source.isBilibiliStream ->
                extractBilibiliRoomId(source.url)?.let { fetchBilibiliHlsCandidates(it, source.id, context) } ?: emptyList()
            else -> listOf(source.url)
        }
    } catch (e: Exception) { emptyList() }
    // 起流前轻量探速: 同批候选里优先可达/低延迟节点; 探测无应答回退原序, 不阻塞起播。
    probeAndOrder(raw, source.isBilibiliStream)
}

/** 单路探速结果: reachable 是否可达, latency 延迟ms(不可达=MAX), code HTTP响应码(-1=握手回退/无码); strong=拿到 2xx 真响应(握手回退的弱可达不算)。 */
private data class Probe(val reachable: Boolean, val latency: Long, val code: Int, val strong: Boolean = false)

/** URL 协议归类: m3u8=hls, flv/fmp4 为直连。 */
private fun urlProto(u: String): String = when {
    u.contains("m3u8", true) -> "hls"
    u.contains("flv", true) -> "flv"
    u.contains("mp4", true) -> "fmp4"
    else -> "?"
}

/** URL 编码归类: 文件名带 hevc/h265 记 hevc, 其余按 avc。 */
private fun urlCodec(u: String): String =
    if (u.contains("hevc", true) || u.contains("h265", true)) "hevc" else "avc"

/**
 * 起流前轻量探速: 并发对各候选发一次 HEAD 读响应码, [PROBE_BUDGET_MS] 内排序。
 * 直连(flv/fmp4)优先于 HLS, 同协议组内按可达性+延迟; 403/404/5xx 沉底。
 * 首路原本置顶守住已选画质档; 首路不可达时让位可达节点。预算内无应答回退原序。
 */
private suspend fun probeAndOrder(urls: List<String>, isBili: Boolean): List<String> {
    if (urls.size <= 1) return urls
    val probed = withTimeoutOrNull(PROBE_BUDGET_MS) {
        withContext(Dispatchers.IO) {
            coroutineScope {
                urls.mapIndexed { i, u ->
                    async { i to runCatching { connectProbe(u, isBili) }.getOrDefault(Probe(false, Long.MAX_VALUE, -1)) }
                }.awaitAll()
            }
        }
    } ?: return urls
    val reachable = probed.filter { it.second.reachable }
    if (reachable.isEmpty()) {
        DiagLog.event("直播预览: 探速 0/${urls.size} 路可达")
        return urls
    }
    // 排序: 先按探速可信度——拿到 2xx 真响应的强可达节点优先; 只有 TCP 握手通的弱可达(黑洞 flv)
    // 沉到强可达之后, 不再被 flv 偏好顶在首路。同可信度内直连优先于 HLS, AVC 优先于 HEVC, 再按延迟升序;
    // 冷却中(上一轮 403/坏 HTTP)的候选单独沉底, 不被置顶规则顶回前面。
    val cmp = compareBy<Pair<Int, Probe>>(
        { if (it.second.strong) 0 else 1 },
        { if (urlProto(urls[it.first]) == "hls") 1 else 0 },
        { if (urlCodec(urls[it.first]) == "hevc") 1 else 0 },
        { it.second.latency }, { it.first }
    )
    val healthy = reachable.filter { !StreamHealth.cooling(urls[it.first]) }
    val cooled = reachable.filter { StreamHealth.cooling(urls[it.first]) }
    val ordered = healthy.sortedWith(cmp).map { urls[it.first] } +
        cooled.sortedWith(cmp).map { urls[it.first] }
    val unreachable = probed.filter { !it.second.reachable }.map { urls[it.first] }
    // 逐路打点: 协议/编码/host末段/响应码/延迟, 便于离线核对 FLV 各路是被拒还是解不了。
    for ((i, p) in probed) {
        val u = urls[i]
        DiagLog.i("直播预览: 探速 ${urlProto(u)}/${urlCodec(u)} ${uriTail(u)} code=${p.code} " +
            (if (p.reachable) "${p.latency}ms" else "不可达"))
    }
    DiagLog.event("直播预览: 探速完成 ${reachable.size}/${urls.size} 路可达")
    val firstCooling = urls.firstOrNull()?.let { StreamHealth.cooling(it) } ?: false
    // 仅当首路是强可达时才守住已选画质档置顶; 弱可达首路让位给强可达 HLS, 避免首路撞黑洞干等。
    val firstStrong = probed.first().second.strong
    return if (firstStrong && !firstCooling) {
        listOf(urls.first()) + ordered.filter { it != urls.first() } + unreachable
    } else {
        ordered + unreachable
    }
}

/** 单次探测: HLS 清单走 GET 读分片行(判 404/空清单); 直连流 HEAD 读响应码, 被拒回退 TCP 握手。 */
private fun connectProbe(url: String, isBili: Boolean): Probe {
    if (urlProto(url) == "hls") return hlsProbe(url, isBili)
    val c = (java.net.URL(url).openConnection() as java.net.HttpURLConnection)
    return try {
        c.instanceFollowRedirects = false
        c.connectTimeout = PROBE_CONNECT_MS
        c.readTimeout = PROBE_CONNECT_MS
        c.requestMethod = "HEAD"
        attachProbeHeaders(c, isBili)
        val t0 = System.nanoTime()
        val code = c.responseCode
        val dt = (System.nanoTime() - t0) / 1_000_000L
        if (code in 200..399) Probe(true, dt, code, strong = true) else Probe(false, Long.MAX_VALUE, code)
    } catch (e: Exception) {
        // HEAD 不被允许/网络异常: 回退 TCP 握手判定可达, 避免误杀只支持 GET 的直连流。
        fallbackConnect(url)
    } finally {
        runCatching { c.disconnect() }
    }
}

/**
 * HLS 清单探测: GET .m3u8 读分片行; 403/404/5xx 或空清单判不可达。HEAD 不读 body,
 * 清单 404 在 HEAD 阶段探不出来, 死 HLS 会被当可达留在池里, 错误重试轮到照样起不来。
 */
private fun hlsProbe(url: String, isBili: Boolean): Probe {
    val c = (java.net.URL(url).openConnection() as java.net.HttpURLConnection)
    return try {
        c.instanceFollowRedirects = false
        c.connectTimeout = PROBE_CONNECT_MS
        c.readTimeout = PROBE_CONNECT_MS
        c.requestMethod = "GET"
        attachProbeHeaders(c, isBili)
        val t0 = System.nanoTime()
        val code = c.responseCode
        val body = runCatching { c.inputStream.bufferedReader().readText() }.getOrElse {
            c.errorStream?.bufferedReader()?.readText() ?: ""
        }
        val dt = (System.nanoTime() - t0) / 1_000_000L
        val segs = body.lines().filter { it.isNotBlank() && !it.startsWith("#") }
        if (code in 200..399 && segs.isNotEmpty()) Probe(true, dt, code, strong = true)
        else Probe(false, Long.MAX_VALUE, code)
    } catch (e: Exception) {
        fallbackConnect(url)
    } finally {
        runCatching { c.disconnect() }
    }
}

private fun attachProbeHeaders(c: java.net.HttpURLConnection, isBili: Boolean) {
    if (isBili) {
        c.setRequestProperty("User-Agent", PROBE_UA)
        c.setRequestProperty("Referer", "https://live.bilibili.com/")
        c.setRequestProperty("Cookie", BiliLiveApi.cookieHeader())
    }
}

/** 回退探测: 只建 TCP/TLS 连接, 不读 body; 失败返回不可达 [Probe]。 */
private fun fallbackConnect(url: String): Probe {
    val c = (java.net.URL(url).openConnection() as java.net.HttpURLConnection)
    return try {
        c.instanceFollowRedirects = false
        c.connectTimeout = PROBE_CONNECT_MS
        c.readTimeout = PROBE_CONNECT_MS
        val t0 = System.nanoTime()
        c.connect()
        Probe(true, (System.nanoTime() - t0) / 1_000_000L, -1)
    } catch (e: Exception) {
        Probe(false, Long.MAX_VALUE, -1)
    } finally {
        runCatching { c.disconnect() }
    }
}

private fun extractBilibiliRoomId(url: String): Long? = runCatching {
    extractRoomIdFromUrl(url)?.let { return@runCatching it }
    // 短链要跟跳转才拿得到房间号。B 站的短链域名不止 b23.tv(还有 bili23.cn / bili2233.cn),
    // 以前只认 b23.tv, 换成别的短链域名就解析不出房间号、取流直接失败。
    var loc: String? = url
    var hops = 0
    while (!loc.isNullOrBlank() && hops < 4) {
        val room = extractRoomIdFromUrl(loc!!)
        if (room != null) return@runCatching room
        val c = java.net.URL(loc).openConnection() as java.net.HttpURLConnection
        c.instanceFollowRedirects = false; c.connectTimeout = 8000; c.readTimeout = 8000
        loc = c.getHeaderField("Location")
        c.disconnect()
        hops++
    }
    null
}.getOrNull()

private fun extractRoomIdFromUrl(url: String): Long? =
    Regex("live\\.bilibili\\.com/(\\d+)").find(url)?.groupValues?.getOrNull(1)?.toLongOrNull()

private fun bilibiliQn(sourceId: String): Int =
    app.orchard.tv.settings.AerialSettings.effectiveLiveQn(sourceId)

/** 偏好标记 → 接口请求 qn: 自动档不锁码率, 请求里按不指定档(qn=0)发。 */
private fun requestQn(sourceId: String): Int {
    val q = bilibiliQn(sourceId)
    return if (q == LiveQualityOptions.AUTO_QN) 0 else q
}

/** 设备是否具备 HEVC(H.265) 解码器(硬解或软解均可); 仅用于过滤 HLS 里的 HEVC 行。探测失败保守按支持处理, 不误剔能解的设备。直连 FLV 的 HEVC 受容器限制单独剔除, 不走这里。 */
private val hevcDecoderSupported: Boolean by lazy {
    runCatching {
        val list = android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS)
        list.codecInfos.any { info ->
            !info.isEncoder && runCatching { info.getCapabilitiesForType("video/hevc") != null }.getOrDefault(false)
        }
    }.getOrDefault(true)
}

private fun fetchBilibiliHlsCandidates(roomId: Long, sourceId: String, context: android.content.Context): List<String> = runCatching {
    val targetQn = bilibiliQn(sourceId)
    val bodyData = BiliLiveApi.playInfo(roomId, requestQn(sourceId)) ?: return@runCatching emptyList()
    // 检测下播：live_status != 1 表示未开播
    val liveStatus = BiliLiveApi.liveStatus(bodyData)
    if (liveStatus != 1) {
        DiagLog.i("B站房间 $roomId 未开播 (status=$liveStatus)")
        return@runCatching emptyList()
    }
    val streams = bodyData.getJSONObject("playurl_info").getJSONObject("playurl").getJSONArray("stream")
    data class StreamItem(val qn: Int, val url: String, val direct: Boolean,
                          val codec: String, val fmt: String, val bitrate: Long)
    val all = mutableListOf<StreamItem>()
    // 被本地规则剔除的条目(原因+条数), 一并打点: 对照 BT 线路表看少的是不是这几类。
    val dropped = mutableListOf<String>()
    for (i in 0 until streams.length()) {
        val s = streams.getJSONObject(i)
        val protocol = s.optString("protocol_name", "")
        // http_stream 为直连流(FLV/fmp4, 低延迟); http_hls 为 HLS(ts) 兜底。两种协议都收。
        val isDirect = protocol == "http_stream"
        val isHls = protocol == "http_hls"
        if (!isDirect && !isHls) continue
        val fmts = s.getJSONArray("format")
        for (j in 0 until fmts.length()) {
            val f = fmts.getJSONObject(j)
            // HLS 只收 ts; 直连流不过滤 format(flv/fmp4 都保留)。
            if (isHls && f.optString("format_name") != "ts") continue
            val codecs = f.getJSONArray("codec")
            for (k in 0 until codecs.length()) {
                val codec = codecs.getJSONObject(k)
                val codecName = codec.optString("codec_name", "avc")
                val isHevc = codecName == "hevc"
                // 直连(FLV)里的 HEVC: media3 FlvExtractor 不识别 FLV 内 HEVC(codec id 12), 起播必撞 3003
                // "Video format not supported: 12"; 实测同一路 HEVC 走 HLS(ts) 可正常解码。故直连 HEVC
                // 一律剔除, 不再让它占直连坑位; HEVC 只保留 HLS 兜底。
                if (isDirect && isHevc) { dropped.add("直连HEVC"); continue }
                // HLS 行: 仅当设备完全没有 HEVC 解码器时才剔除(容器解复用没问题, 卡在硬解/软解)。
                if (isHls && isHevc && !hevcDecoderSupported) { dropped.add("HLS-HEVC无解码"); continue }
                val uiArr = codec.getJSONArray("url_info")
                val baseUrl = codec.getString("base_url")
                val qn = codec.optInt("current_qn", 0)
                val fmtName = f.optString("format_name", "?")
                // 码率优先取最终地址 query 里的 origin_bitrate(kbps, web playurl 里最准);
                // 取不到再回退 codec.bitrate / format.bandwidth(这两个 web 端常缺, 此前一直记成 -1)。
                fun brOf(url: String): Long {
                    val fromUrl = runCatching {
                        java.net.URL(url).query?.split("&")?.mapNotNull {
                            val eq = it.indexOf("="); if (eq <= 0) null else
                                it.substring(0, eq) to it.substring(eq + 1)
                        }?.firstOrNull { it.first == "origin_bitrate" }?.second?.toLongOrNull()
                    }.getOrNull()
                    if (fromUrl != null) return fromUrl
                    val cb = codec.optLong("bitrate", -1L)
                    if (cb >= 0) return cb
                    return f.optLong("bandwidth", -1L)
                }
                // 同一 codec 下的每个 CDN host 都是一条独立候选, 重载时先换备用节点
                for (u in 0 until uiArr.length()) {
                    val ui = uiArr.getJSONObject(u)
                    val url = ui.getString("host") + baseUrl + ui.getString("extra")
                    all.add(StreamItem(qn, url, isDirect, codecName, fmtName, brOf(url)))
                }
            }
        }
    }
    LiveQualityOptions.setOptions(sourceId, BiliLiveApi.acceptedQn(bodyData))
    if (all.isEmpty()) return@runCatching emptyList()
    // low-end 盒子(4 核/2GB 内, 如 DBBOX-A2)软解 1080p AVC 吃不下: 自动档先取低清路, 避开一上来
    // 就撞 1080p 高码率 flv 触发解码器 4003/4006; 手动指定档仍尊重用户选择, 不强制降压。
    val lowEnd = DeviceClass.lowEnd(context)
    val autoLowFirst = targetQn == LiveQualityOptions.AUTO_QN && lowEnd
    // 选档规则: 自动档取默认序第一路(low-end 自动档取最低清); qn=0 取最高; 指定档取不超过上限的最高。
    val selected = when {
        targetQn == LiveQualityOptions.AUTO_QN ->
            if (autoLowFirst) all.minByOrNull { it.qn } else all.firstOrNull()
        targetQn == 0 -> all.maxByOrNull { it.qn }
        else -> all.filter { it.qn <= targetQn }.maxByOrNull { it.qn } ?: all.maxByOrNull { it.qn }
    }
    val selectedQn = selected?.qn ?: -1
    // 候选顺序: 选中档在前(先换备用节点); 兜底档普通盒子按 qn 降序, low-end 自动档按 qn 升序; 同组直连优先。
    val head = all.filter { it.qn == selectedQn }.sortedByDescending { it.direct }
    val tail = all.filter { it.qn != selectedQn }
        .let { if (autoLowFirst) it.sortedBy { it.qn } else it.sortedByDescending { it.qn } }
        .sortedByDescending { it.direct }
    val ordered = head + tail
    LiveQualityOptions.setActiveQn(sourceId, ordered.first().qn)
    // 账号登录态与实际下发档位打点(只记键名/长度/档位, 不记 cookie 原值): 复测用来区分是
    // 登录态没带上、cookie 值残缺/损坏, 还是已登录却被取流接口压回低清。
    val cookieParts = BiliAccount.cookie?.split(";")?.mapNotNull {
        val eq = it.indexOf("=")
        if (eq <= 0) null else it.substring(0, eq).trim() to it.substring(eq + 1).trim()
    }.orEmpty()
    val cookieLen = BiliAccount.cookie?.length ?: 0
    val valLen = cookieParts.joinToString(",") { "${it.first}=${it.second.length}" }
    val hasQuote = cookieParts.any { it.second.startsWith("\"") || it.second.endsWith("\"") }
    val hasPct = cookieParts.any { "%" in it.second }
    // 取流被压到低清(≤250)时, 用同一份 cookie 调 nav 复核服务端是否仍认登录态:
    // login=cookie 有效但取流被风控; anon=cookie 已失效; fail=探测失败(不据此清登录态)。
    val nav = if (selectedQn <= 250) BiliLiveApi.navLoginState() else "skip"
    // 候选轨全量清单: 逐条列出编码/封装/协议/CDN host(不再按 qn 去重, 否则 host 数被吞),
    // 真机日志可直接数出几条、各是什么, 对照 BT 的线路表逐项比对漏了哪几类。
    val candAll = all.mapIndexed { i, c ->
        val host = runCatching { java.net.URL(c.url).host }.getOrDefault("-")
        "#${i + 1} qn=${c.qn} ${c.codec}/${c.fmt}/${if (c.direct) "direct" else "hls"} $host"
    }
    DiagLog.i("直播预览: 候选轨 ${all.size} 条: ${candAll.joinToString(" | ")}")
    if (dropped.isNotEmpty()) DiagLog.i("直播预览: 本地剔除 ${dropped.size} 类: ${dropped.joinToString("、")}")
    DiagLog.i(
        "直播预览: 账号 loggedIn=${BiliAccount.loggedIn} uid=${BiliAccount.uid ?: "-"} " +
            "cookieLen=$cookieLen valLen=[$valLen] quote=$hasQuote pct=$hasPct nav=$nav " +
            "accept_qn=${BiliLiveApi.acceptedQn(bodyData)} 选中=$selectedQn lowEnd=$lowEnd 低清优先=$autoLowFirst"
    )
    // 兜底: nav 明确判未登录才清本地失效登录态; fail(网络/解析异常)绝不清, 避免误登出。
    if (nav == "anon" && BiliAccount.loggedIn) {
        DiagLog.i("直播预览: 服务端复核未登录, 本地 cookie 失效已清除, 需重新扫码登录")
        BiliAccount.clear()
    }
    ordered.map { it.url }
}.getOrElse { emptyList() }

/** 检测B站直播间是否已下播/无流。接口异常(查不到)兜底 false, 不贸然判下播。 */
private fun checkIfOffline(source: LiveSource, context: android.content.Context): Boolean = runCatching {
    if (!source.isBilibiliStream) {
        return@runCatching false
    }
    val roomId = extractBilibiliRoomId(source.url) ?: return@runCatching false
    val data = BiliLiveApi.playInfo(roomId, requestQn(source.id))
    LiveQualityOptions.setOptions(source.id, BiliLiveApi.acceptedQn(data))
    val status = BiliLiveApi.liveStatus(data)
    val hasStream = BiliLiveApi.hasStream(data)
    DiagLog.i("开播检查 room=$roomId status=$status hasStream=$hasStream")
    // 状态位非 1 直接下播; 状态位滞后仍回 1 但流轨全空, 同样按无流离线处理。
    status != 1 || !hasStream
}.getOrDefault(false)

/** 央视网快看(备用源)的固定 id: 本场下播时先换它。 */
private const val CCTV_ID = "preset_2"

/**
 * 一次取流解析出的有序候选。
 * - [pollNext] 向前取, 取完(整池不可用)返回 null, 交上层重拉 playinfo;
 * - [cycleNext] 循环换节点, 整池不可用返回 null(供播放器错误重试: 网络抖一下就想换节点试,
 *   但不能把留给原地重载的候选一次吃光 —— 实测断网时三次错误重试就把 4 路候选全打光,
 *   真正触发重载时只剩"第 4/4 路")。
 */
private class StreamItem(val url: String, val expiresAt: Long) {
    /** 签名是否已过期(留 [SIGN_EXPIRE_MARGIN_SEC] 余量); expiresAt<0 表示无签名, 永不按过期判。 */
    fun expired(nowSec: Long): Boolean = expiresAt > 0L && nowSec > expiresAt - SIGN_EXPIRE_MARGIN_SEC
}

private class StreamCandidates(raw: List<String>) {
    val items = raw.map { StreamItem(it, parseExpires(it)) }
    val urls: List<String> get() = items.map { it.url }
    var index = 0
        private set
    private var cycleIndex = 0

    /** 整池是否都不可用: 全部在冷却期内或签名已过期; 空池也算不可用。 */
    fun allUnhealthy(): Boolean {
        val nowSec = System.currentTimeMillis() / 1000L
        return items.isEmpty() || items.all { StreamHealth.cooling(it.url) || it.expired(nowSec) }
    }

    /**
     * 下一路: 已知坏掉的(冷却期内)和签名已过期的先跳过, 从还能用的那路开始。
     * 整池都不可用时返回 null, 交回上层重新拉 playinfo 取新签名, 不再兜底取旧地址。
     */
    fun pollNext(): String? {
        val nowSec = System.currentTimeMillis() / 1000L
        while (index < items.size) {
            val it = items[index++]
            if (!StreamHealth.cooling(it.url) && !it.expired(nowSec)) return it.url
        }
        return null
    }

    /**
     * 错误重试换节点: 跳过冷却/过期候选与当前已报错的 [exclude], 轮到健康那路; 整池不可用
     * 返回 null, 不再在旧签名候选里打转, 交回耗尽分支走回退/顺延。
     */
    fun cycleNext(exclude: String? = null): String? {
        val nowSec = System.currentTimeMillis() / 1000L
        var guard = 0
        while (guard < items.size) {
            val it = items[cycleIndex % items.size]
            cycleIndex++
            guard++
            if (it.url == exclude) continue
            if (!StreamHealth.cooling(it.url) && !it.expired(nowSec)) return it.url
        }
        return null
    }
}

/** 播放器错误链里解析出的 HTTP 归类结果。 */
private data class HttpErrorProbe(val responseCode: Int, val isManifest: Boolean, val url: String?)

/**
 * 沿异常链找 HttpDataSource.InvalidResponseCodeException, 取出响应码与请求类型。
 * HLS 清单(.m3u8)404 才是源目录/签名失效; 媒体切片(.ts/.m4s 等)404 属于单片取不到,
 * 是瞬时抖动, 应换候选重试, 不能整路判成"地址可能失效"。
 */
private fun extractHttpError(error: PlaybackException): HttpErrorProbe? {
    var cause: Throwable? = error
    repeat(8) {
        val c = cause ?: return null
        if (c is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) {
            val url = c.dataSpec?.uri?.toString()
            val manifest = url?.substringBefore('?')?.lowercase()?.endsWith(".m3u8") == true
            return HttpErrorProbe(c.responseCode, manifest, url)
        }
        cause = c.cause
    }
    return null
}

/** 从取流地址解析 B 站签名过期时间(秒级 epoch); 无 expires 参数返回 -1。 */
private fun parseExpires(url: String): Long =
    Regex("[?&]expires=(\\d+)").find(url)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: -1L

/** 取 URL 的 host+path 末段文件名(截断签名 query), 供日志核对实际协议/节点; 空则返回 ?。 */
private fun uriTail(url: String?): String =
    url?.substringBefore("?")?.substringAfterLast("/")?.ifBlank { "?" } ?: "?"

/**
 * 从取流 URL 反推候选轨描述(qn/编码/封装/协议/host), 用于缓存复用路径补打候选清单——
 * 新解析走 fetchBilibiliHlsCandidates 内的 StreamItem 清单, 缓存池只剩 URL, 靠这里还原,
 * 便于离线核对某房到底有没有 AVC 轨、排在第几位。
 */
private fun describeCandidate(url: String, index: Int): String {
    val host = runCatching { java.net.URL(url).host }.getOrDefault("-")
    val path = url.substringBefore("?").lowercase()
    val qn = Regex("[?&](?:expected_qn|qn)=(\\d+)").find(url)?.groupValues?.getOrNull(1) ?: "?"
    val codec = when (Regex("[?&]codec=(\\d+)").find(url)?.groupValues?.getOrNull(1)) {
        "0" -> "avc"; "1" -> "hevc"; else -> "?"
    }
    val (fmt, proto) = when {
        path.endsWith(".flv") -> "flv" to "direct"
        path.endsWith(".m3u8") -> "ts" to "hls"
        path.endsWith(".fmp4") -> "fmp4" to "hls"
        else -> "?" to "?"
    }
    return "#${index + 1} qn=$qn $codec/$fmt/$proto $host"
}

/** 缓存候选池全量清单打点(顺序即 pollNext 取用顺序)。 */
private fun describePool(urls: List<String>): String =
    urls.mapIndexed { i, u -> describeCandidate(u, i) }.joinToString(" | ")

/**
 * 起流卡死(缓冲恒 0、不抛错误)后的独立链路探测: 不经过 media3, 直接 GET 清单与首分片,
 * 把"清单 403/超时/空分片"坐实到具体一层。打点只记响应码/字节/耗时, 不改动播放器状态。
 * 仅在超时/未就绪兜底里调用一次, 避免常态刷屏。
 */
private fun probeLiveLink(url: String?) {
    if (url.isNullOrBlank()) return
    runCatching {
        val ua = "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
        fun open(u: String): Pair<java.net.HttpURLConnection, Long> {
            val c = (java.net.URL(u).openConnection() as java.net.HttpURLConnection)
            c.setRequestProperty("User-Agent", ua)
            c.setRequestProperty("Referer", "https://live.bilibili.com/")
            c.setRequestProperty("Cookie", BiliLiveApi.cookieHeader())
            c.connectTimeout = 5_000; c.readTimeout = 5_000
            val t0 = System.nanoTime()
            c.connect()
            return c to (System.nanoTime() - t0) / 1_000_000L
        }
        val (mc, mMs) = open(url)
        val mCode = mc.responseCode
        val mBody = runCatching { mc.inputStream.bufferedReader().readText() }.getOrElse {
            mc.errorStream?.bufferedReader()?.readText() ?: ""
        }
        mc.disconnect()
        val segs = mBody.lines().filter { it.isNotBlank() && !it.startsWith("#") }
        // 非 200 时把拒绝响应体截前 200 字符落日志: B站边缘 403 多为风控/IP 不符/签名受限,
        // 响应体文案能直接区分"节点临时拒绝"与"账号/专区受限", 不再只记长度猜原因。
        fun bodySnip(b: String, cap: Int): String {
            val one = b.replace(Regex("\\s+"), " ").trim()
            return if (one.length <= cap) one else one.substring(0, cap) + "…"
        }
        val mBodySnip = if (mCode != 200) bodySnip(mBody, 200) else ""
        // 首分片(相对路径)拼回清单所在目录; 清单为空/403 时没有分片可探。
        val segTail = segs.firstOrNull()
        var segCode = -1; var segBytes = 0L; var segMs = -1L; var segBodySnip = ""
        if (segTail != null) {
            val segUrl = runCatching {
                val base = url.substringBeforeLast("/") + "/"
                base + segTail
            }.getOrDefault(url)
            val (sc, sMs) = open(segUrl)
            segCode = sc.responseCode
            segBytes = runCatching { sc.inputStream.available().toLong() }.getOrDefault(0L)
            if (segCode != 200) {
                segBodySnip = runCatching {
                    bodySnip(sc.errorStream?.bufferedReader()?.readText() ?: "", 120)
                }.getOrDefault("")
            }
            sc.disconnect(); segMs = sMs
        }
        DiagLog.i(
            "直播预览: 链路探测 manifest=$mCode/${mBody.length}B/${mMs}ms 分片=$segCode/${segBytes}B/${segMs}ms " +
                "segments=${segs.size} file=${uriTail(url)}" +
                (if (mBodySnip.isNotEmpty()) " manifestBody=$mBodySnip" else "") +
                (if (segBodySnip.isNotEmpty()) " segBody=$segBodySnip" else "")
        )
    }.getOrElse { DiagLog.i("直播预览: 链路探测异常 ${it.javaClass.simpleName}: ${it.message}") }
}

/** 播放器状态码转中文短名, 诊断日志用; 未知状态回退原始数字。 */
private fun playerStateName(state: Int): String = when (state) {
    Player.STATE_IDLE -> "IDLE"
    Player.STATE_BUFFERING -> "BUFFERING"
    Player.STATE_READY -> "READY"
    Player.STATE_ENDED -> "ENDED"
    else -> "STATE_$state"
}

/** 共用的直播媒体源构造: 初始起播和原地重载走同一套请求头/超时, 避免两处各写一份漂移。 */
private fun buildLiveMediaSource(
    url: String,
    isBili: Boolean,
    context: android.content.Context,
    bytes: java.util.concurrent.atomic.AtomicLong,
): MediaSource {
    val factory = DefaultHttpDataSource.Factory()
        .setUserAgent("Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36")
        // 单片连接/读取超时 10s->5s: 某片卡住时别把缓冲拖空, 快速失败交给换路/重试。
        .setConnectTimeoutMs(5_000).setReadTimeoutMs(5_000)
    if (isBili || url.contains("bilibili.com")) {
        factory.setDefaultRequestProperties(mapOf(
            "Referer" to "https://live.bilibili.com/",
            "Cookie" to BiliLiveApi.cookieHeader()
        ))
    }
    // 默认工厂按 URL/内容识别: .flv/.fmp4 走 extractor 直连, .m3u8 走 HLS; 直连流延迟更低。
    val item = MediaItem.Builder().setUri(Uri.parse(url)).apply {
        // HLS 兜底路: 清单默认按约 3 个分片对齐直播边缘(实测 2500 路 liveOffset 钉在 10.5s),
        // 主动把目标偏移压到 3.5s 档, 对齐官方客户端、相对官方落后收进 2s 内; 下限留 3s 抗抖动,
        // 上限 9s 给 rebuffer 缓冲空间, 不至于追边太狠频繁卡顿。FLV/fmp4 直连是非清单流, 不设直播配置。
        if (url.substringBefore('?').endsWith(".m3u8")) {
            setLiveConfiguration(
                MediaItem.LiveConfiguration.Builder()
                    .setTargetOffsetMs(3_500)
                    .setMinOffsetMs(3_000)
                    .setMaxOffsetMs(9_000)
                    .build()
            )
        }
    }.build()
    // 包一层 DataSource 统计累计下载字节, 供心跳快照估算实际吞吐码率(media3 Format 不带 bitrate)。
    return DefaultMediaSourceFactory(CountingDataSourceFactory(factory, bytes)).createMediaSource(item)
}

/** 委托给底层数据源, 仅在 read 成功返回时累加字节到共享计数器。 */
private class CountingDataSource(
    private val delegate: androidx.media3.datasource.DataSource,
    private val bytes: java.util.concurrent.atomic.AtomicLong,
) : androidx.media3.datasource.DataSource {
    override fun addTransferListener(transferListener: androidx.media3.datasource.TransferListener) =
        delegate.addTransferListener(transferListener)
    override fun open(dataSpec: androidx.media3.datasource.DataSpec): Long = delegate.open(dataSpec)
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val n = delegate.read(buffer, offset, length)
        if (n > 0) bytes.addAndGet(n.toLong())
        return n
    }
    override fun getUri(): android.net.Uri? = delegate.getUri()
    override fun close() = delegate.close()
}

/** [CountingDataSource] 的工厂: 每次加载产出一个委托数据源。 */
private class CountingDataSourceFactory(
    private val delegate: androidx.media3.datasource.DefaultHttpDataSource.Factory,
    private val bytes: java.util.concurrent.atomic.AtomicLong,
) : androidx.media3.datasource.DataSource.Factory {
    override fun createDataSource(): androidx.media3.datasource.DataSource =
        CountingDataSource(delegate.createDataSource(), bytes)
}

/**
 * 坏地址冷却表: 一次原地重载里 4 路候选有 3 路是 BAD_HTTP_STATUS, 失败的往往不是"播放器不行",
 * 而是这几条 URL 本身已经失效(下播/换地址/签名过期)。记住它们, 下次直接从能用的那路起,
 * 省掉每路 2 秒的试错。只在本次进程内有效, 重启后从零开始。
 */
private object StreamHealth {
    private const val COOLDOWN_BASE_MS = 10 * 60 * 1000L
    private const val COOLDOWN_MAX_MS = 30 * 60 * 1000L
    private val badAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    // 同一地址连续失败次数: 越多冷却越长(指数退避), 避免临时抖动被判死后十分钟不复活。
    private val fails = java.util.concurrent.ConcurrentHashMap<String, Int>()

    private fun cooldownMs(url: String): Long {
        val n = fails[url] ?: 1
        val ms = COOLDOWN_BASE_MS * (1L shl (n - 1).coerceAtMost(4))
        return ms.coerceAtMost(COOLDOWN_MAX_MS)
    }

    fun markBad(url: String?) {
        if (url.isNullOrBlank()) return
        fails[url] = (fails[url] ?: 0) + 1
        badAt[url] = android.os.SystemClock.elapsedRealtime()
        DiagLog.i("直播预览: 候选记坏 $url 连续失败=${fails[url]} 冷却=${cooldownMs(url) / 1000}s")
    }

    fun markGood(url: String?) {
        if (url.isNullOrBlank()) return
        if (badAt.remove(url) != null || fails.remove(url) != null) {
            DiagLog.i("直播预览: 候选恢复可用 $url")
        }
    }

    fun cooling(url: String): Boolean {
        val at = badAt[url] ?: return false
        if (android.os.SystemClock.elapsedRealtime() - at > cooldownMs(url)) {
            badAt.remove(url); fails.remove(url)
            DiagLog.i("直播预览: 候选冷却到期复活 $url")
            return false
        }
        return true
    }
}

/**
 * 包装默认解码器工厂: 只记录实际实例化的视频解码器名并归类硬解/软解, 解码器选择与解码行为完全沿用默认实现,
 * 不改播放链路。复测"同 1080p 仍偏柔"时, 先确认直播有没有回退到 google/c2.android 软解。
 */
private class RecordingAdapterFactory(context: android.content.Context) : MediaCodecAdapter.Factory {
    private val delegate = DefaultMediaCodecAdapterFactory(context)

    override fun createAdapter(config: MediaCodecAdapter.Configuration): MediaCodecAdapter {
        val codecName = config.codecInfo.name
        val kind = when {
            codecName.startsWith("OMX.google.") ||
                codecName.startsWith("c2.android.") ||
                codecName.startsWith("c2.google.") -> "软解"
            else -> "硬解"
        }
        DiagLog.i("直播预览: 实际解码 $kind codec=$codecName")
        return delegate.createAdapter(config)
    }
}

/**
 * 解码器选择器: 软解降级旗标为真时, 只挑 c2.android/OMX.google 软解; 否则沿用默认(硬解优先)。
 * 硬解运行时失败(4003)后重建 player 用, 让 ExoPlayer 直接走软解, 不再落回挂掉的硬解器。
 */
private class SoftAwareSelector(
    private val forceSoftware: java.util.concurrent.atomic.AtomicBoolean,
) : MediaCodecSelector {
    override fun getDecoderInfos(
        mimeType: String,
        requiresSecureDecoder: Boolean,
        requiresTunnelingDecoder: Boolean,
    ): List<MediaCodecInfo> {
        val def = MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder)
        if (!forceSoftware.get()) return def
        val sw = def.filter {
            it.name.startsWith("c2.android.") || it.name.startsWith("OMX.google.")
        }
        return sw.ifEmpty { def }
    }
}

/** 注入 [RecordingAdapterFactory] 与软解选择器的渲染工厂: 其余默认工厂行为(解码器回退/扩展渲染器等)保持不变。 */
private class RecordingRenderersFactory(
    context: android.content.Context,
    private val forceSoftware: java.util.concurrent.atomic.AtomicBoolean,
) : DefaultRenderersFactory(context) {
    private val adapterFactory = RecordingAdapterFactory(context)
    private val selector = SoftAwareSelector(forceSoftware)

    init {
        setMediaCodecSelector(selector)
    }

    override fun getCodecAdapterFactory(): MediaCodecAdapter.Factory = adapterFactory
}

/** 30 秒窗口内救场超过 3 次(即第 4 次起), 看门狗才升级成真正的换源。 */
private const val STALL_ESCALATE_TIMES = 4

/** 看门狗升级换源的滑动窗口长度(对齐稳健客户端 20s 重连预算窗口)。 */
private const val STALL_WINDOW_MS = 20_000L

/** 跨横跳累计: 连续这么久没有任何实质播放进展(位置不走/缓冲不涨/不出新帧)即判卡死救场。
 *  与单次缓冲超时不同, 这个累计不被 BUFFERING/READY 横跳里的间歇 READY 打断。 */
private const val STALL_TOTAL_MS = 12_000L

/** 短窗口频繁 rebuffer: 这么短时间内反复进缓冲达到次数, 就主动换下一路候选节点。 */
private const val REBUFFER_WINDOW_MS = 2_000L
private const val REBUFFER_SWITCH_COUNT = 3

/** 换下一路候选后, 给新一路的独立冷启动预算: 避免首路死路吃光窗口、健康路来不及出帧。 */
private const val ROUTE_TIMEOUT_MS = 8_000L

/** 切换起流总封顶: 多次换路累计不超过这个时长, 防止死路无限顺延拖慢切换。 */
private const val TOTAL_CAP_MS = 20_000L

/** 一次"转圈"恢复最多持续多久: 到点才撤加载图并提示一次失败。 */
private const val RECOVER_MAX_MS = 60_000L

/** 换下一路地址之间的间隔, 别把 CDN 打成限流。 */
private const val RECOVER_GAP_MS = 2_000L

/** 遇坏 HTTP 状态后重取流前的短间隔: 已确定这一批地址被拒, 快速回到重拉签名流程。 */
private const val RECOVER_GAP_MS_FAST = 500L

/** 就地恢复成功后往回对齐的安全垫: 提到缓冲最末端起播, 下一秒就会再饿一次。 */
private const val RECOVER_SEEK_BACK_MS = 2_000L

/** 进缓冲后延迟多久仍在缓冲才上加载图: 短于这个时长的切片拉取抖动不闪转圈。 */
private const val BUFFER_VEIL_DELAY_MS = 800L

/** 原地重载救回来之后看门狗的预热: 流已在播, 只留一个采样窗口避开 seek 抖动。 */
private const val RELOAD_WARMUP_MS = 2_000L

/** 绑定 surface 后等待首帧的窗口: 超时仍 rendered 无增量就判这路解码失败, 原地重载。 */
private const val FIRST_FRAME_WATCH_MS = 6_000L

/** 单路起流空转判定: 一路这么久连字节/选中轨/帧都没拿到(节点黑洞), 顺延池内下一条候选。 */
private const val ROUTE_STALL_MS = 4_000L

/** 退避重试: 首次等待基数, 之后指数翻倍(5s→10s→20s)。 */
private const val RECOVER_BACKOFF_BASE_MS = 5_000L

/** 退避重试封顶间隔。 */
private const val RECOVER_BACKOFF_MAX_MS = 30_000L

/** 心跳兜底轮询间隔。 */
private const val HEARTBEAT_INTERVAL_MS = 5_000L

/** 连续这么多个心跳 tick 无新帧且位置不动才判死(3×5s=15s)。 */
private const val HEARTBEAT_DEAD_TICKS = 3

/** 连续这么多个心跳 tick 零出帧即判死(位置假走不算存活; 3×5s=15s, 慢于看门狗兜底)。 */
private const val HEARTBEAT_NOFRAME_TICKS = 3

/** 跨横跳累计兜底的轮询间隔, 与看门狗采样节奏一致。 */
private const val STALL_POLL_MS = 2_000L

/** 起流探速: 整批候选连接探测的总预算, 超时未答即按原序起流, 不阻塞。 */
private const val PROBE_BUDGET_MS = 1_200L

/** 探速单路连接超时。 */
private const val PROBE_CONNECT_MS = 600

/** 探速请求 UA, 与起播媒体源请求头保持一致, 避免探测身份和起播身份不同导致可达性误判。 */
private const val PROBE_UA = "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

/** 心跳判定位置不动的阈值, 与看门狗一致。 */
private const val HEARTBEAT_POS_MIN_MS = 100L

/** 签名过期提前量(秒): 留点余量, 避免边缘刚好过期的地址还送去试播。 */
private const val SIGN_EXPIRE_MARGIN_SEC = 60L

/** 原地重载连续这么多路未就绪就直接重拉 playinfo 取新签名, 不再把旧候选挨个试完。 */
private const val RELOAD_REFETCH_AFTER_BAD = 2
