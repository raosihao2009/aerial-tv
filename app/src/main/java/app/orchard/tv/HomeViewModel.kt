package app.orchard.tv

import android.app.Application
import android.os.Build
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.geometry.Rect
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.orchard.tv.apps.AppCatalog
import app.orchard.tv.apps.AppEntry
import app.orchard.tv.apps.AppNames
import app.orchard.tv.apps.BiliAccount
import app.orchard.tv.apps.BiliLiveApi
import app.orchard.tv.apps.FollowRoom
import app.orchard.tv.apps.LayoutOps
import app.orchard.tv.apps.CustomIcons
import app.orchard.tv.apps.IconLibrary
import app.orchard.tv.apps.SourceLooks
import app.orchard.tv.apps.FOLDER_KEY_PREFIX
import app.orchard.tv.apps.LIVE_KEY_PREFIX
import app.orchard.tv.apps.SOURCE_KEY_PREFIX
import app.orchard.tv.apps.liveEntry
import app.orchard.tv.apps.LayoutStore
import app.orchard.tv.apps.TileArt
import app.orchard.tv.apps.TileArtFactory
import app.orchard.tv.apps.folderEntry
import app.orchard.tv.apps.sourceEntry
import app.orchard.tv.settings.AerialSettings
import app.orchard.tv.settings.Restricted
import app.orchard.tv.system.XgimiBoost
import app.orchard.tv.system.Brightness
import app.orchard.tv.system.DiagLog
import app.orchard.tv.system.HomeStatus
import app.orchard.tv.system.NetworkStatus
import app.orchard.tv.system.SourceKind
import app.orchard.tv.system.SystemProbe
import app.orchard.tv.system.TvSource
import app.orchard.tv.system.VolumeStatus
import app.orchard.tv.ui.home.PinMode
import app.orchard.tv.ui.home.ScreensaverSkips
import app.orchard.tv.ui.home.TileFaces
import app.orchard.tv.ui.theme.Glyph
import app.orchard.tv.ui.theme.canvasDensity
import app.orchard.tv.wallpaper.Wallpapers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A brightness poll closer than this to a step is stale: the light engine applies the write meanwhile. */
private const val POLL_QUIET_MS = 400L

// ===== 新增：直播源数据类 =====
data class LiveSource(
    val id: String,
    val name: String,
    val url: String,
    val isBilibili: Boolean = true,
    val isPreset: Boolean = false,
    val colorIndex: Int = 0,
    val liveStatus: Int = 0,
    val iconTs: Long = 0,
    // —— 关注来源(只读)附加展示字段; 自定义/preset 源保持默认值, 不进持久化 JSON ——
    val subtitle: String = "",
    val faceUrl: String = "",
    val coverUrl: String = "",
    val online: Long = 0L,
    val area: String = "",
    val isFollow: Boolean = false,
) {
    /**
     * 是否按 B 站直播处理。isBilibili 是添加源那一刻算好写进 prefs 的快照, 域名判断规则后来
     * 又扩过(早期只认 b23.tv), 老数据会和 URL 对不上: 取流/开播检查一直带 URL 兜底所以照常能播,
     * 只有菜单单独认 isBilibili, 结果就是这些卡片的上下文菜单没有「直播画质」。统一走这个属性。
     */
    val isBilibiliStream: Boolean
        get() = isBilibili || isBilibiliUrl(url)
}

/**
 * URL 看起来是不是 B 站直播。B 站的短链域名换过几轮(b23.tv / bili23.cn / bili2233.cn), 老的
 * 自定义源用 bili23.cn 这种形态时, 添加那一刻的域名判断没认出来, 取流靠"跳转后看域名"照常能播,
 * 但菜单只认这个标记, 结果上下文菜单里没有「直播画质」。
 */
fun isBilibiliUrl(url: String): Boolean {
    val u = url.lowercase()
    return u.contains("bilibili.com") || u.contains("b23.tv") ||
        u.contains("bili23.cn") || u.contains("bili2233.cn")
}

sealed interface Overlay {
    data object None : Overlay
    data class ControlCenter(val page: CcPage = CcPage.Main) : Overlay
    /** [inFolder]: the menu was opened inside that folder, and closes back to it. */
    data class AppMenu(val key: String, val anchor: Rect, val inFolder: String? = null) : Overlay
    data class Folder(val id: String) : Overlay
    data object HiddenApps : Overlay
    data object HiddenLiveSources : Overlay
    data object Wallpaper : Overlay
    data class Pin(val mode: PinMode, val onDone: () -> Unit) : Overlay
    /** Setting up Kids and Elders mode (Restricted), from Personalize. */
    data object Kids : Overlay
    // ===== 新增：直播源选择菜单 =====
    data object LiveSourceMenu : Overlay
}

enum class CcPage { Main, Inputs, InputSettings, Update, Setup }

/**
 * Tiles a cold start reads whole before showing Home (two rows and a half, as many as can show);
 * see AppCatalog.load.
 */
private const val LEADING_TILES = 13

/** 首屏第一趟加载完成后, 再宽限这么久才算稳定: 期间直播预览错峰、方向键去重。 */
private const val BOOT_SETTLE_MS = 2_000L

/** Time since boot at which the app list is looked at again; see HomeViewModel.catchUpAfterBoot. */
private val BOOT_CATCH_UP_MS = listOf(60_000L, 180_000L)

class HomeViewModel(app: Application) : AndroidViewModel(app) {
    private val context get() = getApplication<Application>()

    companion object {
        @Volatile var instance: HomeViewModel? = null
        fun notifyLiveSourcesChanged() { instance?.reloadLiveSources() }
        fun notifyRestrictedChanged() { instance?.refreshRestricted() }
        fun fetchAvatarNow(id: String, url: String) { instance?.fetchAvatarNow(id, url) }
    }

    init {
        instance = this
        // 自愈: 处在儿童/长辈模式却没有家长密码 —— 锁屏和控制中心都要验证密码, 等于锁死;
        // 这种状态启动时直接把模式关掉, 免得一台电视被永远困在里面。
        if (Restricted.enabled && !AerialSettings.pinSet) {
            Restricted.chooseEnabled(false)
            Restricted.suspend()
        }
    }
    private val store = LayoutStore(app)
    // 直播状态轮询防重入: 救场时 onStatusRefresh 会连续调用本方法。注意必须放在类顶部字段区,
    // 不能搁在方法后面——init 块里就会走 checkLiveStatuses, 后置字段此时还没初始化(null),
    // 第一行 CAS 就会 NPE(此前冷启动黑屏的根因)。
    private val statusCheckBusy = java.util.concurrent.atomic.AtomicBoolean(false)
    private var all: List<AppEntry> = emptyList()

    var apps by mutableStateOf<List<AppEntry>>(emptyList()); private set
    var hiddenApps by mutableStateOf<List<AppEntry>>(emptyList()); private set

    /**
     * Every tile Kids and Elders mode can show, in the owner's Home order: Home's apps with each
     * folder's in its place, the hidden apps, then the inputs not pinned to Home. Only filled while
     * the mode is on or being set up.
     */
    var kidsCandidates by mutableStateOf<List<AppEntry>>(emptyList()); private set

    /** Each folder's apps, by folder id, in the folder's order. */
    var folderApps by mutableStateOf<Map<String, List<AppEntry>>>(emptyMap()); private set

    /** A folder's tile picture with the apps it was made from, so it is redrawn only when they change. */
    private val folderArt = HashMap<String, Pair<List<TileArt>, TileArt>>()
    var loaded by mutableStateOf(false); private set

    /**
     * 冷启动首屏是否已稳定: 网格第一趟加载完成后再宽限 [BOOT_SETTLE_MS] 置真。
     * 稳定前, 直播预览错峰起播、方向键连发帧丢弃, 避免和首帧/贴图/双解码器争抢时把交互拖卡。
     * 非首启(从应用/屏保回桌面)一路置真, 不限制正常操作。
     */
    var bootStable by mutableStateOf(false); private set

    var overlay by mutableStateOf<Overlay>(Overlay.None)
    var movingKey by mutableStateOf<String?>(null); private set
    /** The folder [movingKey] is being moved inside; null when it moves on Home. */
    var movingInFolder by mutableStateOf<String?>(null); private set

    var network by mutableStateOf(NetworkStatus()); private set
    var volume by mutableStateOf(VolumeStatus()); private set

    var sources by mutableStateOf<List<TvSource>>(emptyList()); private set
    /** [sources] without the ones the owner took out of the list (AerialSettings.hiddenSources). */
    val shownSources: List<TvSource> get() = sources.filter { it.id !in AerialSettings.hiddenSources }
    var homeStatus by mutableStateOf(HomeStatus.NotDefault); private set

    /** Panel brightness 0..1, or null when Aerial cannot change it on this TV. */
    var brightness by mutableStateOf<Float?>(null); private set
    var brightnessBoost by mutableStateOf<Boolean?>(null); private set

    /**
     * When the Control Center row last took a step (uptime ms). The light engine reports the new
     * level a moment after the write, so a poll that runs in between must not put the previous step
     * back on screen.
     */
    private var brightnessActedAt = 0L

    /**
     * Levels the row asked for, newest kept: between the repeats of a held key the engine only needs
     * the level it is to end on. Written off the main thread, in order.
     */
    private val brightnessSteps = Channel<Int>(Channel.CONFLATED)

    /** XGIMI's light engine steps its own levels; every other TV steps the panel in percent. */
    private val xgimiBrightness by lazy { SystemProbe.hasXgimiBrightness }

    /**
     * Set when Home is pressed: go back to the top row. Done once the window has focus again,
     * since a focus request made while another app is in front is lost.
     */
    var homeFocusTarget by mutableStateOf(-1)
    /** UI是否处于隐藏状态(按BACK隐藏直播时), HOME按此判断不重置焦点 */
    var uiHidden by mutableStateOf(false)  // -1=不动焦点, 0=首排第一个, 其他=指定卡片索引

    /** When a key, a touch or coming back to the front last reset the idle timer (uptime ms). */
    var lastInputAt by mutableLongStateOf(0L)

    /** Home is the resumed activity: the aerial wallpaper only moves while it is. */
    var resumed by mutableStateOf(false)

    /**
     * Paused only by Home's bounce on Xiaomi (HomeGuardService.backOnPause), and being brought
     * straight back: the wallpaper's film plays on as if still resumed. Let go, it left the window
     * black where the film showed through until Aerial was back 150 ms later, and then started over
     * (MiTV-MFTR0, Android 14).
     */
    var homeBounce by mutableStateOf(false)

    /** In front for the wallpaper's film: resumed, or only bouncing off Home (homeBounce). */
    val filmFront: Boolean get() = resumed || homeBounce

    /** Aerial's screensaver is up (see MainActivity's idle timer). */
    var screensaverVisible by mutableStateOf(false)
    val screensaverSkips = ScreensaverSkips()
    var livePlaying by mutableStateOf(false)
    /** player真正在播(由ChannelFocusPreview直接驱动, 不随焦点/菜单变化), 用于HOME键判断 */
    var liveActuallyPlaying by mutableStateOf(false)
    /** 预览遮罩加载中(蓝胶囊), 由 ChannelFocusPreview 的 loading 态直接驱动; 透传 H5 供加载角标判定 */
    var liveLoading by mutableStateOf(false)
    /** 控制中心是否从直播二级菜单打开(决定HOME关闭路径) */
    var ccFromLiveMenu by mutableStateOf(false)
    /**
     * 控制中心是从直播菜单那颗胶囊进去的, 退回来时焦点要直接落在胶囊上。
     * 用状态从组合期就传进菜单, 卡片在第一帧就不可聚焦, 不和胶囊抢。
     */
    var pillOnMenuReturn by mutableStateOf(false)

    /** 全局轻提示(玻璃胶囊), 自动4s消失 */
    var globalToast by mutableStateOf<String?>(null)
    fun showToast(msg: String) { globalToast = msg }

    // ===== 新增：直播源管理 =====
    val presetLiveSources = listOf(
        LiveSource("preset_0", "央视网", "https://b23.tv/oJgZJqv", isBilibili = true, isPreset = true, colorIndex = 0),
        LiveSource("preset_1", "央视频", "https://b23.tv/anI3d9f", isBilibili = true, isPreset = true, colorIndex = 1),
        LiveSource("preset_2", "央视网快看", "https://b23.tv/zxbwWNq", isBilibili = true, isPreset = true, colorIndex = 2),
        LiveSource("preset_3", "快看", "https://b23.tv/efy30LE", isBilibili = true, isPreset = true, colorIndex = 3),
        LiveSource("preset_4", "东方明珠", "https://b23.tv/djN4x6N", isBilibili = true, isPreset = true, colorIndex = 4),
        LiveSource("preset_5", "我就是邓子", "https://b23.tv/7HCyKBv", isBilibili = true, isPreset = true, colorIndex = 5),
    )
    var currentLiveSourceId by mutableStateOf("preset_0"); private set

    /** 刚选中、还在等新流加载的源; 成功开播才提交为 currentLiveSourceId, 失败则丢弃 */
    var pendingLiveSourceId by mutableStateOf<String?>(null); private set

    /** 手机端「离开直播」请求计数: HomeScreen 监听后把焦点从直播预览卡迁到相邻普通应用卡。 */
    var leaveLiveFocusTick by mutableStateOf(0); private set

    /** 当前记忆路连续被判下播的轮次: 防抖, 避开单轮网络抖动/API限流误报后静默换源。 */
    private var offlineStreakId: String? = null
    private var offlineStreakCount = 0
    /** 连续多少轮轮询确认下播才就近校正; 每轮约 30s, 两轮即约 1 分钟。 */
    private val offlineStreakRounds = 2

    /**
     * 一级菜单当前焦点停留的直播预览卡 source id; 焦点不在直播卡(或浮层打开)时为空串。
     * 与 currentLiveSourceId(上次成功起流的记忆)区分: 手机端判断"正在看哪一路"以焦点为准,
     * 不以选中记忆为准。后台线程读, 用 @Volatile 保证可见性。
     */
    @Volatile var focusedLiveId: String = ""; private set
    @Volatile private var lastFocusRefreshId = ""
    @Volatile private var lastFocusRefreshAt = 0L
    // 进预览即时刷新图: 同一路 10 分钟内不重复解析短链/敲接口。
    private val FOCUS_REFRESH_INTERVAL = 10 * 60 * 1000L
    fun setFocusedLiveId(id: String) {
        val old = focusedLiveId
        focusedLiveId = id
        if (old != id) DiagLog.i("焦点直播卡: $old -> $id")
        if (id.isBlank()) return
        val now = System.currentTimeMillis()
        if (id == lastFocusRefreshId && now - lastFocusRefreshAt < FOCUS_REFRESH_INTERVAL) return
        lastFocusRefreshId = id
        lastFocusRefreshAt = now
        viewModelScope.launch(Dispatchers.IO) {
            val src = liveAll.firstOrNull { it.id == id } ?: return@launch
            if (!isBilibiliUrl(src.url)) return@launch
            val roomId = resolveBiliRoomId(src.url) ?: return@launch
            runCatching { app.orchard.tv.apps.LiveAvatar.ensureCached(context, id, roomId, force = true) }
            runCatching { app.orchard.tv.apps.LiveAvatar.ensureCoverCached(context, id, roomId, force = true) }
        }
    }

    /**
     * 主屏当前焦点停留的应用/信号源/文件夹卡片 key; 供手机端应用菜单标出遥控器焦点卡。
     * 后台线程读, 用 @Volatile 保证可见性。
     */
    @Volatile var focusedAppKey: String = ""; private set
    fun setFocusedAppKey(key: String) { focusedAppKey = key }

    /** 画质等偏好变更后自增, 驱动当前预览源用新参数重新取流(源 id 不变也强制重载)。 */
    var liveQualityReloadTick by mutableStateOf(0); private set

    fun reloadLiveQuality() { liveQualityReloadTick++ }
    var liveSources by mutableStateOf<List<LiveSource>>(emptyList()); private set
    /** 未按模式过滤的完整直播源列表([liveSources] 是它在儿童/长辈模式下的过滤视图)。 */
    private var liveAll: List<LiveSource> = emptyList()

    /** 儿童/长辈模式下只留选中的那几路; 没进模式时全给。 */
    private fun liveShown(s: LiveSource) = !Restricted.active || (LIVE_KEY_PREFIX + s.id) in Restricted.allowed
    var hiddenLiveSources by mutableStateOf<List<LiveSource>>(emptyList()); private set

    // ===== 关注来源(只读) =====
    /** 关注列表映射出的只读源(不进 custom_list/隐藏/排序), 仅供预览查找与菜单渲染。 */
    var followSources by mutableStateOf<List<LiveSource>>(emptyList()); private set
    var followLoading by mutableStateOf(false); private set
    /** 关注组首轮头像直链下载已结束(含失败): 此前整页卡片先不显示, 等齐再一起淡入; 失败卡纯色槽兜底。 */
    var followAvatarsReady by mutableStateOf(false); private set
    /** 已登录 B 站账号(关注列表依赖登录态)。 */
    val followLoggedIn: Boolean get() = BiliAccount.loggedIn
    /** 关注组是否对外可见: 儿童/长辈模式、未登录、接口兜底空列表时整段隐藏。 */
    val followVisible: Boolean
        get() = !Restricted.active && followLoggedIn && followSources.isNotEmpty()

    /** 预览/兜底用的全部可见源: 自定义可见集 + 关注集(去重)。儿童/长辈模式下只留自定义白名单源。 */
    val previewSources: List<LiveSource>
        get() = if (Restricted.active) liveSources
        else (liveSources + followSources).distinctBy { it.id }

    fun resolveSource(id: String): LiveSource? =
        previewSources.firstOrNull { it.id == id }

    /**
     * 当前在播关注房已失效(关注全灭/退登/受限/被移出可见集)时, 回落自定义第一路开播源;
     * 挑不到开播台再退第一个有地址的自定义源, 不硬磕旧关注房导致画面卡住。
     */
    private fun fallbackCustomLiveIfNeeded() {
        val cur = currentLiveSourceId
        val curGone = cur.startsWith("follow_") || liveSources.none { it.id == cur }
        if (!curGone) return
        val fallback = liveSources.firstOrNull { it.url.isNotBlank() && it.liveStatus == 1 }
            ?: liveSources.firstOrNull { it.url.isNotBlank() }
        if (fallback != null) {
            DiagLog.i("关注失效: 在播 $cur 回落自定义 ${fallback.id}")
            showToast(context.getString(R.string.st_live_follow_fallback))
            pickSourceById(fallback.id)
        }
    }


    /** 手机端刚保存/改了某路直播地址: 不等 30s 状态轮询, 即时异步拉一次主播头像; 落盘后重算图标时间戳刷新卡片。 */
    fun fetchAvatarNow(id: String, url: String) {
        if (!isBilibiliUrl(url)) return
        viewModelScope.launch(Dispatchers.IO) {
            val roomId = resolveBiliRoomId(url) ?: return@launch
            runCatching { app.orchard.tv.apps.LiveAvatar.ensureCached(context, id, roomId) }
            runCatching { app.orchard.tv.apps.LiveAvatar.ensureCoverCached(context, id, roomId) }
            // 顺带解析主播昵称做默认名/占位: 缓存下来, 仅当当前名还是占位(空/"直播")时回填, 用户自定义过的名字不动。
            val anchorName = runCatching { app.orchard.tv.apps.BiliLiveApi.anchorName(roomId) }.getOrNull()
            if (!anchorName.isNullOrBlank()) {
                app.orchard.tv.apps.LiveAvatar.cacheName(context, id, anchorName)
                withContext(Dispatchers.Main) {
                    val cur = liveAll.find { it.id == id }
                    if (cur != null && (cur.name.isBlank() || cur.name == "直播")) renameLiveSource(id, anchorName)
                }
            }
            withContext(Dispatchers.Main) { reloadLiveSources() }
        }
    }

    init {
        reloadLiveSources()
        val prefs = context.getSharedPreferences("live_sources", android.content.Context.MODE_PRIVATE)
        currentLiveSourceId = prefs.getString("selected_id", "preset_0") ?: "preset_0"
        // 合并列表: 启动即拉一次关注开播列表(未登录/儿童长辈模式由 refreshFollowSources 内部兜底置空)。
        if (followLoggedIn && !Restricted.active) refreshFollowSources()
        // 关注列表定时轮询: 登录且非儿童长辈模式时每 30s 静默刷新开播状态/在线房; 登出/进模式即停并清空。
        viewModelScope.launch(Dispatchers.IO) {
            snapshotFlow { Pair(followLoggedIn, Restricted.active) }.collect { (loggedIn, restricted) ->
                if (!loggedIn || restricted) {
                    withContext(Dispatchers.Main) {
                        followSources = emptyList(); followLoading = false; followAvatarsReady = false
                        fallbackCustomLiveIfNeeded()
                    }
                    return@collect
                }
                // 登录态刚翻 true: 先立即拉一次开播列表, 不等首轮 30s 轮询, 否则手机页关注组
                // 会停在上一轮(未登录前)的旧残留/空态, 要手动刷新网页才出现。
                runCatching { refreshFollowSources(silent = true) }
                while (true) {
                    delay(30_000)
                    if (!followLoggedIn || Restricted.active) break
                    runCatching { refreshFollowSources(silent = true) }
                }
            }
        }
        // 关注房全灭(轮询后名单变空): 若当前在播的是已失效关注房, 回落自定义开播源, 不卡在旧房。
        viewModelScope.launch(Dispatchers.IO) {
            snapshotFlow { followSources.isEmpty() }.collect { empty ->
                if (empty) withContext(Dispatchers.Main) { fallbackCustomLiveIfNeeded() }
            }
        }
    }

    fun reloadLiveSources() {
        val prefs = context.getSharedPreferences("live_sources", android.content.Context.MODE_PRIVATE)
        val customJson = prefs.getString("custom_list", "[]") ?: "[]"
        val saved = runCatching {
            val arr = org.json.JSONArray(customJson)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                LiveSource(
                    id = o.getString("id"),
                    name = o.getString("name"),
                    url = o.getString("url"),
                    isBilibili = o.optBoolean("isBilibili", true),
                    isPreset = o.optBoolean("isPreset", false),
                    colorIndex = o.optInt("colorIndex", 0),
                )
            }
        }.getOrDefault(emptyList())
        val overrides = org.json.JSONObject(prefs.getString("overrides", "{}") ?: "{}")
        val hidden = prefs.getStringSet("hidden", emptySet()) ?: emptySet()
        val all = mutableListOf<LiveSource>()
        fun iconTsFor(id: String): Long =
            app.orchard.tv.apps.LiveAvatar.resolve(context, id)?.let { it.lastModified() } ?: 0L
        // 重建只刷新名称/地址/顺序等持久化项, 旧内存里的开播状态与配色要按 id 带过去,
        // 否则任一写操作后 liveStatus 归零, 网格角标全体消失, 得等下一轮轮询才恢复。
        // 注意只能从 liveSources(本轮轮询刚刷新过状态的可见集) + hiddenLiveSources(隐藏集) 取旧态;
        // liveAll 是上一轮 reload 留下的陈旧副本, 轮询不会回写它的 liveStatus, 拿它当旧态等于把状态清零。
        val oldById = (liveSources + hiddenLiveSources).associateBy { it.id }
        presetLiveSources.forEach { p ->
            val ov = overrides.optJSONObject(p.id)
            val name = ov?.optString("name")?.takeIf { it.isNotEmpty() } ?: p.name
            val url = ov?.optString("url")?.takeIf { it.isNotEmpty() } ?: p.url
            val old = oldById[p.id]
            all.add(p.copy(name = name, url = url, iconTs = iconTsFor(p.id),
                liveStatus = old?.liveStatus ?: 0, colorIndex = old?.colorIndex ?: p.colorIndex))
        }
        all.addAll(saved.map { s ->
            val old = oldById[s.id]
            s.copy(iconTs = iconTsFor(s.id), liveStatus = old?.liveStatus ?: 0,
                colorIndex = old?.colorIndex ?: s.colorIndex)
        })
        val savedOrder = prefs.getString("order", null)?.split(",")?.filter { it.isNotEmpty() } ?: emptyList()
        val ordered = mutableListOf<LiveSource>()
        savedOrder.forEach { id -> all.find { it.id == id }?.let { ordered.add(it) } }
        all.forEach { if (it.id !in savedOrder) ordered.add(it) }
        liveAll = ordered.filter { it.id !in hidden }
        liveSources = liveAll.filter(::liveShown)
        // 模式里选中的那几路里没有当前这一路(甚至一路都没选): 换个能播的, 否则预览起不来。
        if (liveSources.none { it.id == currentLiveSourceId }) {
            currentLiveSourceId = liveSources.firstOrNull()?.id ?: ""
        }
        hiddenLiveSources = ordered.filter { it.id in hidden }
        // 开机时上次选择的源可能已被删除/隐藏，回退到第一个可用源，避免直播永不加载
        if (liveSources.none { it.id == currentLiveSourceId }) {
            currentLiveSourceId = liveSources.firstOrNull()?.id ?: "preset_0"
            context.getSharedPreferences("live_sources", android.content.Context.MODE_PRIVATE)
                .edit().putString("selected_id", currentLiveSourceId).apply()
        }
        checkLiveStatuses()
    }

    fun checkLiveStatuses() {
        // 救场时 onStatusRefresh 会连续调用本方法, 断网期间更容易叠成好几轮并发:
        // 每轮 11 个源全都 DNS 失败, 一秒能刷几十条, 把预览/看门狗记录挤出环形缓冲。
        if (!statusCheckBusy.compareAndSet(false, true)) return
        kotlinx.coroutines.GlobalScope.launch(kotlinx.coroutines.Dispatchers.IO) {
        try {
            // 外网不通时这轮没有意义: 每个源都会超时/解析失败, 只等下一轮(网络恢复后自然成功)。
            if (!app.orchard.tv.system.SystemProbe.online(context)) {
                app.orchard.tv.system.DiagLog.i("直播状态: 网络不可达, 跳过本轮")
                return@launch
            }
            val biliSources = liveSources.filter {
                it.url.isNotBlank()
            }
            // 每批最多并行6个
            kotlinx.coroutines.coroutineScope {
                biliSources.chunked(6).forEach { batch: List<LiveSource> ->
                    val results = batch.map { src: LiveSource ->
                        async<Pair<String, Int>> {
                            src.id to runCatching {
                                // 手动跟随重定向, HttpURLConnection的instanceFollowRedirects不可靠
                                var redirectUrl = src.url
                                var conn: java.net.HttpURLConnection? = null
                                repeat(5) {
                                    conn = (java.net.URL(redirectUrl).openConnection() as java.net.HttpURLConnection).apply {
                                        instanceFollowRedirects = false
                                        connectTimeout = 5000; readTimeout = 5000
                                        setRequestProperty("User-Agent", "Mozilla/5.0")
                                    }
                                    val code = conn!!.responseCode
                                    val loc = conn!!.getHeaderField("Location")
                                    conn!!.disconnect()
                                    if ((code == 301 || code == 302 || code == 303 || code == 307 || code == 308) && !loc.isNullOrBlank()) {
                                        redirectUrl = if (loc.startsWith("http")) loc else java.net.URL(java.net.URL(redirectUrl), loc).toString()
                                    } else {
                                        return@repeat
                                    }
                                }
                                val finalUrl = redirectUrl
                                // 只在判定不出 B 站直播间时记一条, 避免每 30 秒 10 条轮询日志
                                // 把预览/看门狗记录挤出 600 行环形缓冲
                                if (!finalUrl.contains("live.bilibili.com")) {
                                    app.orchard.tv.system.DiagLog.i("直播状态: ${src.id} 非 B 站地址=$finalUrl")
                                }
                                // 只在最终URL是B站直播间时才查询状态, 其他源返回0(未知)
                                if (!finalUrl.contains("live.bilibili.com")) return@runCatching 0
                                val roomId = Regex("live\\.bilibili\\.com/(?:h5/)?(\\d+)").find(finalUrl)?.groupValues?.get(1)
                                if (roomId.isNullOrBlank()) return@runCatching 0
                                // 用 play info 端点: 一次同时拿到开播状态和该房真实可选档(accept_qn),
                                // 把档位收进缓存, 避免未取流的源在菜单里走兜底假档位(如只有原画的房
                                // 被显示成 原画/蓝光/超清)。
                                val data = app.orchard.tv.apps.BiliLiveApi.playInfo(roomId.toLong())
                                val qns = app.orchard.tv.apps.BiliLiveApi.acceptedQn(data)
                                if (qns.isNotEmpty()) app.orchard.tv.apps.LiveQualityOptions.setOptions(src.id, qns)
                                // 顺带缓存主播头像(7 天内不重拉), 作为该直播卡的默认图标; 非 B 站源进不到这里。
                                runCatching { app.orchard.tv.apps.LiveAvatar.ensureCached(context, src.id, roomId.toLong()) }
                                runCatching { app.orchard.tv.apps.LiveAvatar.ensureCoverCached(context, src.id, roomId.toLong()) }
                                // 状态位 1 且流轨非空才算开播; 状态位滞后但空轨按无流离线。data 为 null
                                // 属接口异常, 记 0(未知), 不与真下播混在一起被连续两轮切源。
                                when {
                                    data == null -> 0
                                    app.orchard.tv.apps.BiliLiveApi.liveStatus(data) == 1 &&
                                        app.orchard.tv.apps.BiliLiveApi.hasStream(data) -> 1
                                    else -> 2
                                }
                            }.getOrElse {
                                // 断网/DNS 失败时每个源都会报一条: 11 个源一批就是 11 条, 30 秒
                                // 一轮, 两批并发时一秒内能刷 30+ 条, 600 行环形缓冲很快被占满,
                                // 把预览/看门狗的记录挤出去。这类"整批都失败"的错误只留批次汇总。
                                val m = it.message ?: ""
                                val dnsOrOffline = m.contains("Unable to resolve host") ||
                                    m.contains("Failed to connect") ||
                                    m.contains("Connection refused")
                                if (!dnsOrOffline) {
                                    app.orchard.tv.system.DiagLog.i("直播状态: ${src.id} 错误: $m")
                                }
                                0
                            }
                        }
                    }.awaitAll()
                    results.forEach { (id, status) ->
                        // 开播状态三处内存副本一起回写: 可见集、全量副本、隐藏集。只更可见集的话,
                        // 全量/隐藏集里仍是旧状态, 下次 reload 从它们取旧态就会把状态带偏。
                        fun stamp(list: List<LiveSource>) =
                            list.map { if (it.id == id) it.copy(liveStatus = status) else it }
                        liveSources = stamp(liveSources)
                        liveAll = stamp(liveAll)
                        hiddenLiveSources = stamp(hiddenLiveSources)
                    }
                    app.orchard.tv.system.DiagLog.i("直播状态: 一批完成 $results")
                }
            }
            // 防抖就近校正: 当前记忆路连续 N 轮确认下播, 且正在前台预览、没有正在起流的新源时,
            // 就近挑一路仍开播的源切过去。全灭就不动, 留给预览侧进待机壁纸; 不在前台预览也不静默换。
            // 候选池含关注房(当前在播的可能就是 follow_ 源)。
            val cur = resolveSource(currentLiveSourceId)
            if (cur != null) {
                val offlineNow = cur.liveStatus == 2
                when {
                    offlineNow && offlineStreakId == cur.id -> offlineStreakCount++
                    offlineNow -> { offlineStreakId = cur.id; offlineStreakCount = 1 }
                    else -> { offlineStreakId = null; offlineStreakCount = 0 }
                }
                if (offlineNow && offlineStreakCount >= offlineStreakRounds && livePlaying && pendingLiveSourceId == null) {
                    val next = nearestLiveFromCurrent(cur.id)
                    if (next != null) {
                        app.orchard.tv.system.DiagLog.i("直播状态: ${cur.id} 连续 $offlineStreakCount 轮下播, 就近切到 ${next.id}")
                        pickSourceById(next.id)
                        offlineStreakId = null; offlineStreakCount = 0
                    }
                }
            }
        } finally {
            statusCheckBusy.set(false)
        }
        }
    }

    fun getAllLiveSources(): List<LiveSource> = liveSources

    fun selectLiveSource(id: String) {
        val s = liveSources.find { it.id == id } ?: return
        if (s.url.isBlank()) return
        currentLiveSourceId = id
        context.getSharedPreferences("live_sources", android.content.Context.MODE_PRIVATE)
            .edit().putString("selected_id", id).apply()
    }

    /** 菜单里选中一个新源: 先挂起, 等新流真正开播才提交 */
    fun pickLiveSource(id: String) {
        val exists = liveSources.any { it.id == id }
        DiagLog.i("观看选源: id=$id 存在=$exists 旧pending=$pendingLiveSourceId current=$currentLiveSourceId playing=$livePlaying 焦点=$focusedAppKey")
        if (!exists) return
        // 上一个源还挂起未提交就被新点击覆盖: 记录被覆盖的旧 pending, 复测时判断是否手机端重复起流/叠加点击导致一路路切不过去。
        if (pendingLiveSourceId != null && pendingLiveSourceId != id) {
            DiagLog.i("观看选源: 覆盖挂起源 $pendingLiveSourceId -> $id")
        }
        pendingLiveSourceId = id
    }

    /** 关注房映射为只读 LiveSource(不进持久化)。 */
    private fun FollowRoom.toLiveSource(): LiveSource = LiveSource(
        id = "follow_$roomId",
        name = uname,
        url = url,
        isBilibili = true,
        isPreset = false,
        liveStatus = liveStatus,
        iconTs = app.orchard.tv.apps.LiveAvatar.resolve(context, "follow_$roomId")?.lastModified() ?: 0L,
        subtitle = title,
        faceUrl = face,
        coverUrl = cover,
        online = online,
        area = areaName,
        isFollow = true,
    )

    /** 后台拉取 B 站关注开播列表, 回填 followSources; 未登录/失败/儿童长辈模式置空。
     *  先回填名单, 头像/封面按列表直链并发下载、到一张补一张, 不等全量下完才渲染。
     *  @param silent 定时轮询走静默: 不置 followLoading, 避免菜单反复闪"加载中"。 */
    fun refreshFollowSources(silent: Boolean = false) {
        if (!followLoggedIn || Restricted.active) {
            followSources = emptyList(); followLoading = false
            followAvatarsReady = false
            return
        }
        // 首轮(非 silent)整页等齐头像: 下载结束前卡片先不显示; 静默轮询不重锁, 逐路补图即可。
        if (!silent) { followLoading = true; followAvatarsReady = false }
        viewModelScope.launch(Dispatchers.IO) {
            // 失败(网络/接口异常)不判成"无开播": 保留现状不回退, 避免按钮点一下就被甩回自定义。
            val rooms = runCatching { BiliLiveApi.followLiveList() }.getOrNull()
            if (rooms == null) {
                withContext(Dispatchers.Main) { followLoading = false; followAvatarsReady = true }
                return@launch
            }
            // 先把名单铺上去(头像/封面暂缺), 列表立即可选; 图到了再逐路刷新。
            val t0 = SystemClock.uptimeMillis()
            val initial = rooms.map { it.toLiveSource() }
            withContext(Dispatchers.Main) {
                followSources = initial
                followLoading = false
            }
            // 并发限流每批 4 路; 直链下载头像+封面。各路 iconTs 先在 IO 侧攒到 pending,
            // 每批结束一次性合并回表 —— 不再每下完一路就把整个 followSources map 重建一次,
            // 否则 23 路会触发最多 23 次全表重组(焦点索引/网格一起重挂)。
            val pending = LinkedHashMap<String, Long>()
            var batches = 0
            kotlinx.coroutines.coroutineScope {
                rooms.chunked(4).forEach { batch ->
                    batches++
                    batch.map { f ->
                        async {
                            val id = "follow_${f.roomId}"
                            runCatching {
                                app.orchard.tv.apps.LiveAvatar.ensureAvatarByUrl(context, id, f.face)
                                // 封面直链 cover_from_user 在 hit_ab=true 时常回空; 空值不再放弃,
                                // 转走房间信息接口(roomCover)兜底取横版封面, 供切源过渡幕布/垫图使用。
                                if (!f.cover.isNullOrBlank()) {
                                    app.orchard.tv.apps.LiveAvatar.ensureCoverByUrl(context, id, f.cover)
                                } else {
                                    app.orchard.tv.apps.LiveAvatar.ensureCoverCached(context, id, f.roomId)
                                }
                            }
                            val avatarTs = app.orchard.tv.apps.LiveAvatar.resolve(context, id)?.lastModified() ?: 0L
                            val coverTs = app.orchard.tv.apps.LiveAvatar.coverFile(context, id)
                                .let { if (it.exists()) it.lastModified() else 0L }
                            synchronized(pending) { pending[id] = maxOf(avatarTs, coverTs) }
                        }
                    }.awaitAll()
                    // 本批 4 路完成后一次性合并回表: 回表次数从路数压到批次数。
                    withContext(Dispatchers.Main) {
                        followSources = followSources.map { s ->
                            val ts = synchronized(pending) { pending[s.id] }
                            if (ts != null) s.copy(iconTs = ts) else s
                        }
                    }
                }
            }
            // 头像下载协程全部结束(含各路失败)后放行: 整组一起淡入, 失败卡纯色槽兜底。
            withContext(Dispatchers.Main) { followAvatarsReady = true }
            DiagLog.i("关注列表刷新: 路数=${rooms.size} 批次=$batches 耗时=${SystemClock.uptimeMillis() - t0}ms")
        }
    }

    /** 按 id 统一选源: 命中关注集走关注链路, 否则走自定义源存在性校验。 */
    fun pickSourceById(id: String) {
        if (followSources.any { it.id == id }) {
            pendingLiveSourceId = id
        } else {
            pickLiveSource(id)
        }
    }

    /** 手机端远程唤回主屏: 退出屏保、收起浮层, 让挂起待开播的直播预览能被激活起流。
     *  注意: 不改动 uiHidden(沉浸隐藏)。是否藏网格由"焦点在不在直播预览卡 + 既有沉浸态"决定,
     *  远程切源前若正沉浸在直播预览卡上, 切完应继续藏着, 不该把网格强制亮出来(像手动调出应用菜单)。 */
    fun wakeFromIdle() {
        DiagLog.i("远程唤起: 关屏保=${screensaverVisible} 隐藏UI=$uiHidden 浮层=$overlay 焦点=$focusedAppKey")
        screensaverVisible = false
        // 人在文件夹/菜单浮层里时, 网格不可聚焦、预览层不激活; 远程观看必须先退回主屏,
        // 否则挂起的源没人消费, 手机端点了「在电视端观看」也不起流。
        overlay = Overlay.None
    }

    /** 从当前记忆路出发, 挑列表索引距离最近的一路仍开播源; 全灭返回 null。候选池含关注房。 */
    private fun nearestLiveFromCurrent(excludeId: String?): LiveSource? {
        val list = previewSources
        val origin = list.indexOfFirst { it.id == currentLiveSourceId }.let { if (it < 0) 0 else it }
        return list.withIndex()
            .filter { (_, s) -> s.id != excludeId && s.liveStatus == 1 }
            .minByOrNull { (i, _) -> kotlin.math.abs(i - origin) }?.value
    }

    /**
     * 当前在播源被删除/隐藏后的收尾: 按下播同款就近顺延到一路仍开播的源(挑不到再退第一个可见源),
     * 不再硬磕 preset_2; 提示按操作类型区分「已被删除 / 已被隐藏」, 不用"已下播"措辞。
     * @param verb "删除" / "隐藏"
     */
    private fun reselectAfterRemoved(removedId: String, removedName: String, verb: String) {
        if (currentLiveSourceId != removedId) return
        val next = nearestLiveFromCurrent(excludeId = removedId) ?: liveSources.firstOrNull()
        currentLiveSourceId = next?.id ?: "preset_2"
        pendingLiveSourceId = null
        context.getSharedPreferences("live_sources", android.content.Context.MODE_PRIVATE)
            .edit().putString("selected_id", currentLiveSourceId).apply()
        val msg = if (next != null) "「$removedName」已被$verb，请观看「${next.name}」"
                  else "「$removedName」已被$verb，暂无可观看的直播"
        showToast(msg)
        DiagLog.i("在播源被$verb: id=$removedId 顺延到=${next?.id ?: "无"}")
    }

    /** 新流开播成功: 提交选中态并落盘 */
    fun commitPendingLiveSource() {
        val id = pendingLiveSourceId ?: return
        DiagLog.i("观看选源: 开播成功提交 id=$id")
        currentLiveSourceId = id
        pendingLiveSourceId = null
        context.getSharedPreferences("live_sources", android.content.Context.MODE_PRIVATE)
            .edit().putString("selected_id", id).apply()
    }

    /** 新源失败: 丢弃挂起, 选中态留在旧源 */
    fun cancelPendingLiveSource() {
        val old = pendingLiveSourceId
        if (old != null) DiagLog.i("观看选源: 挂起被取消 id=$old")
        pendingLiveSourceId = null
    }

    /** 手机端「离开直播」: 触发一次焦点从直播预览卡向外迁移。 */
    fun requestLeaveLiveFocus() { leaveLiveFocusTick++ }

    fun onLiveSourceDeleted(id: String, verb: String = "删除") {
        val name = (liveSources + hiddenLiveSources).find { it.id == id }?.name ?: id
        reselectAfterRemoved(id, name, verb)
    }

    fun addCustomLiveSource(name: String, url: String) {
        val id = "custom_" + System.currentTimeMillis()
        val source = LiveSource(
            id = id,
            name = name.ifBlank { "直播" },
            url = url.trim(),
            isBilibili = isBilibiliUrl(url),
            isPreset = false,
            colorIndex = (liveSources.size) % 5,
        )
        liveSources = liveSources + source
        saveCustomList()
    }

    fun removeLiveSource(id: String) {
        val s = liveSources.find { it.id == id } ?: return
        if (s.isPreset) return
        liveSources = liveSources - s
        saveCustomList()
        reselectAfterRemoved(id, s.name, "删除")
    }

    fun moveLiveSource(from: Int, to: Int) {
        if (from !in liveSources.indices || to !in liveSources.indices) return
        val list = liveSources.toMutableList()
        val item = list.removeAt(from)
        list.add(to, item)
        liveSources = list
        saveCustomList()
    }

    fun hideLiveSource(id: String) {
        if (id == "preset_2") return
        val source = liveSources.find { it.id == id } ?: return
        hiddenLiveSources = hiddenLiveSources + source
        liveSources = liveSources.filter { it.id != id }
        val prefs = context.getSharedPreferences("live_sources", android.content.Context.MODE_PRIVATE)
        val hidden = (prefs.getStringSet("hidden", emptySet()) ?: emptySet()).toMutableSet()
        hidden.add(id)
        prefs.edit().putStringSet("hidden", hidden).commit()
        notifyLiveSourcesChanged()
        reselectAfterRemoved(id, source.name, "隐藏")
    }

    fun unhideLiveSource(id: String) {
        val source = hiddenLiveSources.find { it.id == id } ?: return
        hiddenLiveSources = hiddenLiveSources - source
        liveSources = liveSources + source
        val prefs = context.getSharedPreferences("live_sources", android.content.Context.MODE_PRIVATE)
        val hidden = (prefs.getStringSet("hidden", emptySet()) ?: emptySet()).toMutableSet()
        hidden.remove(id)
        prefs.edit().putStringSet("hidden", hidden).commit()
        notifyLiveSourcesChanged()
    }

    fun renameLiveSource(id: String, newName: String) {
        liveSources = liveSources.map {
            if (it.id == id) it.copy(name = newName.ifBlank { it.name }) else it
        }
        saveCustomList()
    }

    fun updateLiveSourceUrl(id: String, newUrl: String) {
        liveSources = liveSources.map {
            if (it.id == id) it.copy(
                url = newUrl.trim(),
                isBilibili = newUrl.contains("b23.tv") || newUrl.contains("live.bilibili.com")
            ) else it
        }
        saveCustomList()
    }

    private fun saveCustomList() {
        val arr = org.json.JSONArray()
        liveSources.filter { !it.isPreset }.forEach {
            arr.put(org.json.JSONObject().put("id", it.id).put("name", it.name)
                .put("url", it.url).put("isBilibili", it.isBilibili).put("colorIndex", it.colorIndex)
                .put("isPreset", false))
        }
        val order = liveSources.joinToString(",") { it.id }
        context.getSharedPreferences("live_sources", android.content.Context.MODE_PRIVATE)
            .edit().putString("custom_list", arr.toString())
            .putString("order", order).apply()
    }

    /** The phone page's arranging: the tile menu's steps, without the focus moves that go with them on the TV. */
    // Declared before init, which hands it to AppCatalog.
    private val layoutOps: LayoutOps = object : LayoutOps {
        override fun move(key: String, target: String) { store.move(key, target); arrange() }
        override fun moveInFolder(key: String, target: String) { store.moveInFolder(key, target); arrange() }
        override fun hide(key: String) = this@HomeViewModel.hide(key)
        override fun unhide(key: String) = this@HomeViewModel.unhide(key)
        override fun toFolder(key: String, id: String?) { putInFolder(key, id) }
        override fun outOfFolder(key: String) = takeOutOfFolder(key)
        override fun ungroup(id: String) = this@HomeViewModel.ungroup(id)
    }

    private var loadJob: Job? = null

    /** A tile picture set or removed from the phone page; see CustomIcons.onChange; before init, which registers it. */
    private val customIconsChanged: () -> Unit = {
        DiagLog.i("自定义图标已变更; 重新加载桌面")
        reload()
    }

    init {
        AppCatalog.renameFolder = ::renameFolder
        AppCatalog.pinSource = ::pinSourceById
        AppCatalog.layout = layoutOps
        reload()
        // The light engine is written off the main thread: a held key repeats every few tens of ms,
        // and doing the HAL call on the key's own thread left the row lagging behind the picture.
        viewModelScope.launch(Dispatchers.Default) {
            for (level in brightnessSteps) SystemProbe.setXgimiBrightnessLevel(level)
        }
        // A tile picture set or removed from the phone page.
        CustomIcons.onChange(customIconsChanged)
        // Library pictures that arrived, or the library turned on or off.
        viewModelScope.launch { snapshotFlow { IconLibrary.version }.drop(1).collect { reload() } }
        offerSetupOnce()
        // An input's device or name, chosen from its tile's menu or the phone page.
        viewModelScope.launch { snapshotFlow { SourceLooks.all }.drop(1).collect { if (loaded) arrange() } }
        // An app renamed on the phone page.
        viewModelScope.launch { snapshotFlow { AppNames.all }.drop(1).collect { if (loaded) arrange() } }
        viewModelScope.launch { snapshotFlow { AerialSettings.previewApps }.drop(1).collect { if (loaded) arrange() } }
        // Into or out of Kids and Elders mode, or its tiles chosen: another Home.
        viewModelScope.launch {
            snapshotFlow { listOf(Restricted.active, Restricted.enabled, Restricted.allowed, overlay == Overlay.Kids, AerialSettings.pinSet) }.drop(1).collect {
                if (loaded) {
                    liveSources = liveAll.filter(::liveShown)
                    if (liveSources.none { it.id == currentLiveSourceId }) currentLiveSourceId = liveSources.firstOrNull()?.id ?: ""
                    arrange(); prepareFaces()
                }
            }
        }
        // What the mode keeps away or warns of, said at the top of Home.
        viewModelScope.launch {
            snapshotFlow { Restricted.blocked }.drop(1).collect { b ->
                if (b != null) notify(context.getString(R.string.kids_blocked, b.first), Glyph.Kids)
            }
        }
        viewModelScope.launch { snapshotFlow { Restricted.warning }.drop(1).collect { w -> if (w != null) notify(w.first, Glyph.Kids) } }
        // Another number of apps a row: the artwork again if four a row wants it larger, else
        // every face at the new size, before the tiles draw them.
        //
        // 进出儿童/长辈模式也会改列数(4 列), 但这不该重拉整份目录: reload() 要把 30 张卡片在
        // 新尺寸上重画一遍(实测 3.8 秒), 退模式时这几秒就是"点完关闭这个模式, 界面卡住"的根源。
        // 模式引起的列数变化交给上面那条(只 arrange+prepareFaces), 桌面直接用现有的图缩放;
        // 用户在个性化里真改了列数, 才重画。
        viewModelScope.launch {
            var inMode = Restricted.active
            snapshotFlow { AerialSettings.homeColumns }.drop(1).collect {
                if (!loaded) return@collect
                val modeNow = Restricted.active
                if (modeNow != inMode) {
                    inMode = modeNow
                    return@collect
                }
                if (TileArtFactory.fitColumns()) reload() else prepareFaces()
            }
        }
    }

    /**
     * Installed from the APK alone (issue #213): nothing granted Aerial what install.sh does, and
     * Home is still the stock launcher. Control Center's setup page says how to finish, once, a
     * few seconds in, when Home Guard would have bound if it were on.
     */
    private fun offerSetupOnce() {
        val prefs = context.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)
        if (prefs.getBoolean("setup_offered", false)) return
        viewModelScope.launch {
            delay(4_000)
            val granted = context.checkCallingOrSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
            val status = SystemProbe.homeStatus(context)
            if (status == HomeStatus.NotDefault && !granted && (overlay != Overlay.None || screensaverVisible)) return@launch
            prefs.edit().putBoolean("setup_offered", true).apply()
            if (status == HomeStatus.NotDefault && !granted) overlay = Overlay.ControlCenter(CcPage.Setup)
        }
    }

    /** PackageManager's change counter when the list was last loaded (Android 8+). */
    private var packagesSeen = 0

    /**
     * Apps installed or removed while Aerial was in the background (from an app store in front)
     * send no broadcast Aerial hears: it listens only while started. Catch up when Home comes back
     * (issue #55). Before Android 8 there is no change counter; the reload is cheap, tiles are cached.
     */
    /** 守护模式状态被手机端或其他链路改动后, 强制按受限规则重排桌面, 避免状态监听漏触发导致桌面不切。 */
    fun refreshRestricted() { if (loaded) { arrange(); prepareFaces() } }

    fun reloadIfPackagesChanged() {
        if (!loaded) return
        if (Build.VERSION.SDK_INT >= 26 && context.packageManager.getChangedPackages(packagesSeen) == null) return
        reload()
    }

    fun reload() {
        if (Build.VERSION.SDK_INT >= 26) {
            packagesSeen = context.packageManager.getChangedPackages(0)?.sequenceNumber ?: packagesSeen
        }
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            val ctx = context
            val started = SystemClock.uptimeMillis()
            // The inputs are probed while the apps load: one after the other, a cold start waited
            // for both in turn (0.1-0.8 s more on the TVs in issues #452, #454, #537).
            val probing = async(Dispatchers.Default) { SystemProbe.sources(ctx) }
            // A cold start reads only the first rows' tiles whole; the rest follow just after.
            val first: ((Set<String>) -> Set<String>)? = if (loaded) null else { installed -> store.leading(LEADING_TILES, installed) }
            all = AppCatalog.load(ctx, first)
            // Where it went: waiting for a thread, the package queries, the tiles, then waiting for
            // the main thread (busy with Home's first frames on a cold start).
            val (from, queried, done) = AppCatalog.lastTiming
            val now = SystemClock.uptimeMillis()
            DiagLog.i("${all.size} 个应用, 耗时 ${now - started} ms (等待 ${from - started}, 查询 ${queried - from}, " +
                "卡片 ${done - queried}, 主列表 ${now - done})")
            sources = probing.await()
            arrange()
            prepareFaces()
            val wasLoaded = loaded
            if (!wasLoaded) {
                DiagLog.i("桌面加载完成: ${apps.size} 张卡片, ${sources.size} 个输入源, 耗时 ${SystemClock.uptimeMillis() - started} ms")
                catchUpAfterBoot()
            }
            loaded = true
            // Counted from this load's own list: a second Home (the guard starting MainActivity
            // again just after a cold start, Xiaomi MiTV-MFTR0) loads at the same time, and a count
            // kept in AppCatalog was cleared by the other one's second pass, leaving this Home's
            // placeholders on screen for good.
            val waiting = all.count { it.art.placeholder }
            if (!wasLoaded) {
                // 冷启动: 全量图标、第二趟选中态贴图、图标库刷新错到首屏稳定后再做, 不跟首帧、
                // 焦点动画、壁纸与直播解码器抢 CPU/内存。bootStable 同时作为直播预览错峰起播
                // 和方向键连发去重的闸门。
                viewModelScope.launch {
                    delay(BOOT_SETTLE_MS)
                    bootStable = true
                    if (waiting > 0) {
                        val rest = SystemClock.uptimeMillis()
                        all = AppCatalog.load(ctx)
                        arrange()
                        prepareFaces()
                        DiagLog.i("$waiting 张卡片在 ${SystemClock.uptimeMillis() - rest} ms 后补齐")
                    }
                    refreshIconLibrary()
                }
            } else {
                // 非首启(从应用/屏保回桌面): 没有冷启动争抢, 直接补齐, 闸门放开。
                bootStable = true
                if (waiting > 0) {
                    val rest = SystemClock.uptimeMillis()
                    all = AppCatalog.load(ctx)
                    arrange()
                    prepareFaces()
                    DiagLog.i("$waiting 张卡片在 ${SystemClock.uptimeMillis() - rest} ms 后补齐")
                }
                refreshIconLibrary()
            }
        }
    }

    /** Ready-made pictures for the apps just loaded, in the background; Home reloads when some arrive. */
    private fun refreshIconLibrary() {
        val installed = all.mapTo(HashSet()) { it.packageName }
        viewModelScope.launch {
            if (IconLibrary.refresh(installed)) IconLibrary.changed()
        }
    }

    private suspend fun prepareFaces(entries: List<AppEntry>, focused: Boolean = false) {
        val dm = context.resources.displayMetrics
        withContext(Dispatchers.Default) {
            TileFaces.prepare(entries.map { it.art }.filterNot { it.placeholder }, dm.widthPixels, canvasDensity(dm), focused)
        }
    }

    private var facesJob: Job? = null

    /**
     * The tiles' faces, in the background: made on each tile's first draw, the whole grid's held up
     * the main thread at once (see TileFaces). Then the top row's faces at the focused size, which a
     * tile otherwise makes the first time it is focused, on the main thread.
     */
    private fun prepareFaces() {
        val shown = apps + folderApps.values.flatten()
        facesJob?.cancel()
        facesJob = viewModelScope.launch {
            val started = SystemClock.uptimeMillis()
            prepareFaces(shown)
            DiagLog.i("卡片封面绘制完成, 耗时 ${SystemClock.uptimeMillis() - started} ms")
            delay(1_000)
            // 选中态贴图按整屏可见卡片预生成: 不只第一排, 否则聚焦到第二排时要在绘制线程
            // 现场裁图(低端 Mali-G31 上这一下就是一帧卡顿)。
            prepareFaces(apps, focused = true)
        }
    }

    /**
     * Taking over early in a boot, Aerial can list the apps before the system has registered them
     * all, and apps that were already installed send no broadcast later: the missing ones stayed
     * missing until Aerial restarted (Konka LED60R1, issue #394; old Konka on Android 5.1, #170).
     * Looks again a minute and three minutes into the boot, and changes Home only if the list did.
     */
    private fun catchUpAfterBoot() {
        if (SystemClock.elapsedRealtime() >= BOOT_CATCH_UP_MS.last()) return
        viewModelScope.launch {
            for (at in BOOT_CATCH_UP_MS) {
                val wait = at - SystemClock.elapsedRealtime()
                if (wait <= 0) continue
                delay(wait)
                val again = AppCatalog.load(context)
                if (again.map { it.key }.toSet() == all.map { it.key }.toSet()) continue
                DiagLog.i("${again.size - all.size} 个应用在开机稍后补齐")
                all = again
                arrange()
            }
        }
    }

    private fun arrange() {
        // Pinned TV inputs share the grid, order and hiding with the apps.
        val pinned = shownSources.filter { it.id in AerialSettings.pinnedSources }.map { sourceEntry(context, it) }
        AppCatalog.pinnedSources = pinned
        AppCatalog.sources = shownSources
        // The inputs Android itself lists can play behind Home through a TvView; the ones Aerial
        // makes up for TCL, Skyworth and the like open only in the maker's own player.
        Wallpapers.setSources(
            shownSources.filter { (it.kind == SourceKind.Hdmi || it.kind == SourceKind.DisplayPort) && '/' in it.id }
                .map { it.id to (it.deviceName?.let { d -> "${it.label} · $d" } ?: it.label) },
        )
        // Names typed on the phone page stand in for the apps' own, everywhere Home shows one.
        val named = all.map { e -> AppNames.of(e.key)?.let { e.copy(label = it) } ?: e }
        val arrangement = store.arrange(named + pinned) { folder, inside ->
            val shown = inside.take(9).map { it.art }
            val art = folderArt[folder.id]?.takeIf { (made, _) -> made.size == shown.size && made.indices.all { made[it] === shown[it] } }?.second
                ?: TileArtFactory.forFolder(shown).also { folderArt[folder.id] = shown to it }
            folderEntry(folder, art)
        }
        // With a PIN set the phone page can set the mode up too.
        val kids = Restricted.enabled || overlay == Overlay.Kids || AerialSettings.pinSet
        // 面板一打开就要能列出卡片, 所以这份候选名单无条件算; 只有包名登记还看 kids。
        // (之前跟着 kids 判空, 没设密码时窗口里"直播卡片"就是一片空白。)
        kidsCandidates = run {
            val unpinned = shownSources.filter { it.id !in AerialSettings.pinnedSources }.map { sourceEntry(context, it) }
            arrangement.home.flatMap { e -> e.folder?.let { arrangement.folders[it.id].orEmpty() } ?: listOf(e) } +
                arrangement.hidden + unpinned + liveSources.map { liveEntry(context, it) }
        }
        AppCatalog.kidsCandidates = kidsCandidates
        if (kids) noteKidsPackages()
        apps = when {
            // 直播卡片走「直播」菜单(不在桌面网格里), 不能混进应用卡片。
            Restricted.active -> Restricted.allowed.filterNot { it.startsWith(LIVE_KEY_PREFIX) }
                .mapNotNull { key -> kidsCandidates.firstOrNull { it.key == key } }
            else -> AerialSettings.previewApps.takeIf { it > 0 }?.let { arrangement.home.take(it) } ?: arrangement.home
        }
        AppCatalog.home = arrangement.home
        AppCatalog.folderApps = arrangement.folders
        AppCatalog.hiddenApps = arrangement.hidden
        AppCatalog.folders = arrangement.home.filter { it.folder != null }
        folderApps = arrangement.folders
        hiddenApps = arrangement.hidden
    }

    /** Each input intent's player package, by the intent's URI: resolving it is a PackageManager query. */
    private val players = HashMap<String, String?>()

    private fun playerOf(source: TvSource): String? = players.getOrPut(source.intent.toUri(0)) {
        source.intent.component?.packageName
            ?: runCatching { context.packageManager.resolveActivity(source.intent, 0)?.activityInfo?.packageName }.getOrNull()
    }

    /** The packages Home Guard lets through in the mode, and the inputs' players it keeps away otherwise. */
    private fun noteKidsPackages() {
        val allowed = kidsCandidates.filter { it.key in Restricted.allowed && !it.key.startsWith(LIVE_KEY_PREFIX) }
            .mapNotNullTo(HashSet()) { e -> e.source?.let(::playerOf) ?: e.component.packageName }
        Restricted.notePackages(allowed, sources.mapNotNullTo(HashSet(), ::playerOf))
    }

    /**
     * Leaves Kids and Elders mode for now, once the PIN is right; it comes back by itself. The PIN
     * also unlocks the rest, as any PIN entry does: the parent who just typed it was asked again on
     * opening Settings right after (issue #718). Locked again as ever, on an app, the screensaver,
     * standby or Home.
     */
    fun leaveKidsMode() {
        // 没有家长密码就没有什么可"验证"的: 直接放行, 否则人会被锁在模式里出不来。
        if (!AerialSettings.pinSet) {
            Restricted.chooseEnabled(false)
            Restricted.suspend()
            overlay = Overlay.None
            return
        }
        overlay = Overlay.Pin(PinMode.Unlock) {
            Restricted.suspend()
            overlay = Overlay.None
        }
    }

    /** Opens the mode's setup: with the PIN, or choosing one first, since leaving the mode needs it. */
    fun setUpKidsMode() {
        if (!AerialSettings.pinSet) overlay = Overlay.Pin(PinMode.Create) { overlay = Overlay.Kids }
        else whenUnlocked { overlay = Overlay.Kids }
    }

    /** An app or folder on Home, or an app inside a folder. */
    fun entry(key: String): AppEntry? = apps.firstOrNull { it.key == key } ?: folderApps.values.flatten().firstOrNull { it.key == key }

    /** The folders on Home, in order, for "Move to Folder". */
    fun folders() = store.folders()

    /**
     * Puts [key] into folder [id], or into a new folder named after what the app is, which takes
     * its place on Home. Returns the folder's key.
     */
    fun putInFolder(key: String, id: String?): String {
        val names = context.resources.getStringArray(R.array.folder_names)
        val app = entry(key)
        // Firmware apps are what most folders on a TV are for.
        val base = if (app != null && !app.removable && app.source == null) names[0] else context.getString(R.string.folder_default)
        val taken = store.folders().map { it.name }.toSet()
        val name = generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base $it" }.first { it !in taken }
        val folder = store.putInFolder(key, id, name)
        arrange()
        return FOLDER_KEY_PREFIX + folder
    }

    fun takeOutOfFolder(key: String) {
        store.takeOutOfFolder(key)
        arrange()
    }

    fun renameFolder(id: String, name: String) {
        store.renameFolder(id, name)
        arrange()
    }

    fun ungroup(id: String) {
        store.ungroup(id)
        folderArt.remove(id)
        arrange()
    }

    /** Drops the picture chosen on the phone page; the tile goes back to the app's own artwork. */
    fun resetIcon(key: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { CustomIcons.clear(key) }
            CustomIcons.changed()
        }
    }

    /** A line at the top of Home that goes away by itself, confirming a choice made out of sight. */
    var notice by mutableStateOf<String?>(null); private set
    var noticeGlyph by mutableStateOf(Glyph.Power); private set
    private var noticeJob: Job? = null

    fun notify(text: String, glyph: Glyph = Glyph.Power) {
        notice = text
        noticeGlyph = glyph
        noticeJob?.cancel()
        noticeJob = viewModelScope.launch {
            delay(4000)
            notice = null
        }
    }

    /** What the TV opens when switched on, named as Home names it; null for nothing. */
    fun bootTargetLabel(): String? {
        AerialSettings.bootApp?.let { pkg -> return entry(pkg)?.label ?: hiddenApps.firstOrNull { it.key == pkg }?.label ?: pkg }
        val id = AerialSettings.bootSource ?: return null
        return entry(SOURCE_KEY_PREFIX + id)?.label ?: sources.firstOrNull { it.id == id }?.label
    }

    /**
     * Opens [pkg] or the input [sourceId] when the TV is switched on, or nothing with both null,
     * and says so: the choice is made in a menu, and what it replaced is otherwise gone unseen.
     */
    fun chooseBootTarget(pkg: String? = null, sourceId: String? = null) {
        val before = bootTargetLabel()
        if (pkg != null) AerialSettings.chooseBootApp(pkg) else AerialSettings.chooseBootSource(sourceId)
        val after = bootTargetLabel()
        when {
            after == null -> before?.let { notify(context.getString(R.string.notice_boot_off, it)) }
            before != null && before != after -> notify(context.getString(R.string.notice_boot_switch, after, before))
            else -> notify(context.getString(R.string.notice_boot_on, after))
        }
    }

    /** Takes [source] out of the inputs list, and off Home, or puts it back (issues #279 #744). */
    fun setSourceHidden(source: TvSource, hidden: Boolean) {
        AerialSettings.setSourceHidden(source.id, hidden)
        arrange()
    }

    /** The phone page pins by input id. */
    private fun pinSourceById(id: String, pinned: Boolean) {
        sources.firstOrNull { it.id == id }?.let { setSourcePinned(it, pinned) }
    }

    /** Pins a TV input to Home (as the first tile, where it is easiest to reach) or takes it off. */
    fun setSourcePinned(source: TvSource, pinned: Boolean) {
        AerialSettings.setPinned(source.id, pinned)
        arrange()
        if (pinned) {
            val key = apps.firstOrNull { it.source?.id == source.id }?.key
            val first = apps.firstOrNull()?.key
            if (key != null && first != null && key != first) {
                store.move(key, first)
                arrange()
            }
        }
    }

    fun refreshSystem() {
        viewModelScope.launch {
            val ctx = context
            // Brightness off the main thread too: on MiTV without picture_backlight its first read
            // probes the panel over binder (MitvPanel.usable).
            val (n, v, s) = withContext(Dispatchers.Default) {
                Triple(SystemProbe.network(ctx), SystemProbe.volume(ctx), SystemProbe.sources(ctx))
            }
            // Home status before the brightness, apart from it: a brightness read that waits on a
            // vendor binder must not keep the panel saying "not the default home" (issue #892).
            homeStatus = withContext(Dispatchers.Default) { SystemProbe.homeStatus(ctx) }
            val level = withContext(Dispatchers.Default) { Brightness.level(ctx) }
            network = n; volume = v
            // TvSource holds an Intent, which has no value equality; compare what a tile shows.
            // The route too: a corrected Xiaomi source id changes nothing a tile shows.
            fun shown(list: List<TvSource>) = list.map { listOf(it.id, it.label, it.deviceName, it.intent.toUri(0)) }
            if (shown(s) != shown(sources)) { sources = s; arrange() } else sources = s
            brightness = level
        }
    }

    /**
     * What Control Center shows that changes while it is open with nothing to tell us: whether Home
     * Guard is bound (it binds a few seconds after Aerial starts, and the panel kept showing "not the
     * default home screen" until it was opened again) and the brightness, if something else sets it.
     * The volume and the network have broadcasts of their own (refreshSystem, refreshNetwork), and the
     * input list is not rebuilt here. Assigning equal values redraws nothing.
     */
    /**
     * Inputs again, for the inputs page while it lists none. Skyworth skyT963 (1AA46_V58FP,
     * Android 9) fills its source list some 30 s after boot, after Aerial has loaded and while it
     * stays in front, so nothing re-probed it (PR #507, by Sakurasan, checked on that TV).
     */
    fun refreshSources(again: Boolean = false) {
        viewModelScope.launch {
            val ctx = context
            val s = withContext(Dispatchers.Default) { SystemProbe.sources(ctx) }
            if (s.isEmpty()) return@launch
            // [again]: the inputs page opening. The list is read at start and on package changes, so
            // a cable pulled since stayed "connected" (XGIMI RS20 Pro Max, issue #1483). Only what
            // the page shows is compared; Intent has no equality of its own.
            fun shown(l: List<TvSource>) = l.map { listOf(it.id, it.label, it.connected, it.deviceName, it.hidden) }
            if (sources.isEmpty() || again && shown(s) != shown(sources)) { sources = s; arrange() }
        }
    }

    fun refreshPanel() {
        viewModelScope.launch {
            val ctx = context
            homeStatus = withContext(Dispatchers.Default) { SystemProbe.homeStatus(ctx) }
            brightness = withContext(Dispatchers.Default) { Brightness.level(ctx) }
        }
    }

    suspend fun discoverBrightnessBoost() {
        XgimiBoost.discover(context)
        refreshBrightness()
    }

    /** Poll the light engine and Boost together, including changes from the native overlay. */
    fun refreshBrightness() {
        viewModelScope.launch {
            val (level, boost) = withContext(Dispatchers.Default) {
                Brightness.level(context) to XgimiBoost.enabled()
            }
            // A step taken while this read was in flight is newer than the level it read; the poll
            // after the key is released puts the light engine's own answer back.
            if (SystemClock.elapsedRealtime() - brightnessActedAt < POLL_QUIET_MS) return@launch
            brightness = level
            brightnessBoost = boost
        }
    }

    fun refreshNetwork() { network = SystemProbe.network(context) }

    /**
     * For the volume broadcast, one per step. It used to run refreshSystem, which read the level,
     * then the inputs and brightness, and only then showed that level: holding a key on the slider,
     * the steps outran those reads, and it jumped back to older levels (issue #445).
     */
    fun refreshVolume() { volume = SystemProbe.volume(context) }

    fun adjustVolume(direction: Int) {
        SystemProbe.adjustVolume(context, direction)
        volume = SystemProbe.volume(context)
    }

    fun adjustBrightness(direction: Int) {
        val current = brightness
        if (xgimiBrightness && current != null) {
            // Step from what the row shows and hand the write to the queue: the key's own thread
            // stays free, and the row moves with the picture instead of after it.
            if (brightnessBoost == true && direction > 0) return
            // One step down from 10+ is ordinary 10; subsequent steps use DLP levels 9..1.
            val next = if (brightnessBoost == true) 1f else Brightness.xgimiStep(current, direction) ?: return
            if (brightnessBoost != null) brightnessBoost = false
            brightness = next
            brightnessActedAt = SystemClock.elapsedRealtime()
            brightnessSteps.trySend(Math.round(next * SystemProbe.xgimiBrightnessMax))
            return
        }
        brightness = Brightness.adjust(context, direction)
    }

    fun toggleMute() {
        SystemProbe.toggleMute(context)
        volume = SystemProbe.volume(context)
    }

    /** Runs [action] at once, or after the parental PIN when one is set (issue #10). */
    /** On a locked Home, says so (where it is unlocked) and returns true: the caller opens no menu. */
    fun noteHomeLocked(): Boolean {
        if (!AerialSettings.homeLocked) return false
        notify(context.getString(R.string.home_locked_notice), Glyph.Shield)
        return true
    }

    fun whenUnlocked(action: () -> Unit) {
        // 没设密码时"锁着"是没有意义的: 记错/没设过密码的机器不该被永远卡住。
        if (!AerialSettings.locked || !AerialSettings.pinSet) action()
        else overlay = Overlay.Pin(PinMode.Unlock) { overlay = Overlay.None; action() }
    }

    fun hide(key: String) {
        store.hide(key)
        arrange()
    }

    fun unhide(key: String) {
        store.unhide(key)
        arrange()
    }

    /** Starts moving [key] on Home, or inside the open folder [folder] (issue #1344). */
    fun startMove(key: String, folder: String? = null) {
        overlay = folder?.let { Overlay.Folder(it) } ?: Overlay.None
        movingKey = key
        movingInFolder = folder
    }

    /** Moves the app being moved by [delta] slots in the visible grid, or in its folder's. */
    fun moveBy(delta: Int) {
        val key = movingKey ?: return
        val folder = movingInFolder
        val list = if (folder != null) folderApps[folder].orEmpty() else apps
        val from = list.indexOfFirst { it.key == key }
        if (from < 0) return
        val to = (from + delta).coerceIn(0, list.lastIndex)
        if (to == from) return
        if (folder != null) store.moveInFolder(key, list[to].key) else store.move(key, list[to].key)
        arrange()
    }

    fun endMove() { movingKey = null; movingInFolder = null }

    /**
     * Home was pressed. On Home itself focus goes back to the top row, as on tvOS; coming back
     * from an app opened from the grid, focus stays on that app's tile.
     */
    /** 自增计数器，HOME键被按下时自增，HomeScreen监听它恢复UI */
    var homePressCount by mutableStateOf(0); private set

    fun onHomePressed(fromOtherApp: Boolean = false) {
        screensaverVisible = false
        AerialSettings.relock()
        val wasOverlay = overlay
        val fromLiveMenu = ccFromLiveMenu

        // 决定HOME后焦点去向
        homeFocusTarget = when {
            // 从其他App回来: 不动焦点(规则1)
            fromOtherApp -> -1
            // 隐藏UI状态下: 只显示一级菜单, 不调焦点(规则4)
            wasOverlay is Overlay.None && uiHidden -> -1
            // 一级界面(无浮层且未隐藏): 回首排第一个(规则2/3)
            wasOverlay is Overlay.None -> 0
            // 控制中心从二级菜单打开: 关全部浮层, 不调焦点(规则6, 由overlay-close恢复)
            wasOverlay is Overlay.ControlCenter && fromLiveMenu -> -1
            // 控制中心从一级打开+直播在播: 只关控制中心, 不调焦点(由overlay-close恢复原焦点)(规则7)
            wasOverlay is Overlay.ControlCenter && liveActuallyPlaying -> -1
            // 控制中心从一级打开+没在播: 回首排第一个(规则8)
            wasOverlay is Overlay.ControlCenter -> 0
            // 二级菜单/隐藏UI: 只关菜单, 不动焦点(规则4/5)
            else -> -1
        }

        overlay = Overlay.None
        ccFromLiveMenu = false
        movingKey = null
        homePressCount++
        movingInFolder = null
    }

    override fun onCleared() {
        CustomIcons.removeOnChange(customIconsChanged)
        if (AppCatalog.renameFolder == ::renameFolder) AppCatalog.renameFolder = null
        if (AppCatalog.pinSource == ::pinSourceById) AppCatalog.pinSource = null
        if (AppCatalog.layout === layoutOps) AppCatalog.layout = null
    }
}

/** 跟随短链/重定向到最终 B 站直播间地址, 提取房间号; 非 B 站或解析失败返回 null。 */
private fun resolveBiliRoomId(url: String): Long? {
    var redirectUrl = url
    var finalUrl = url
    repeat(5) {
        runCatching {
            val conn = java.net.URL(redirectUrl).openConnection() as java.net.HttpURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 5000; conn.readTimeout = 5000
            conn.setRequestProperty("User-Agent", "Mozilla/5.0")
            val code = conn.responseCode
            val loc = conn.getHeaderField("Location")
            conn.disconnect()
            if (code in 301..308 && !loc.isNullOrBlank()) {
                redirectUrl = if (loc.startsWith("http")) loc
                else java.net.URL(java.net.URL(java.net.URL(url), loc), "").toString()
                finalUrl = redirectUrl
            } else {
                finalUrl = redirectUrl
            }
        }.onFailure { return null }
    }
    if (!finalUrl.contains("live.bilibili.com")) return null
    return Regex("live\\.bilibili\\.com/(?:h5/)?(\\d+)").find(finalUrl)?.groupValues?.get(1)?.toLongOrNull()
}
