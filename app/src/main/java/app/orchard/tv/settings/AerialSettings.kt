package app.orchard.tv.settings

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import android.os.SystemClock
import app.orchard.tv.apps.IconLibrary
import app.orchard.tv.apps.BiliAccount
import app.orchard.tv.guard.GuardSetup
import app.orchard.tv.system.DeviceClass
import app.orchard.tv.wallpaper.AerialQuality
import java.security.MessageDigest

/**
 * How the focused app shows itself, named after tvOS's Accessibility > Increase Contrast > Focus Style.
 *
 * tvOS's standard focus relies on the Siri Remote's touch surface: the icon tilts with the thumb, and
 * that motion is what the eye follows. With the D-pad remotes these TVs ship with, the icon only
 * grows, and owners lost track of it. High Contrast adds a white frame and is the default here.
 */
enum class FocusStyle(val key: String) {
    Standard("standard"), HighContrast("high_contrast");

    companion object {
        fun of(key: String?) = entries.firstOrNull { it.key == key } ?: HighContrast
    }
}

/**
 * Where interface sounds come from. The TV's own are silent wherever its key sound setting is off,
 * which many TVs ship with (Sony, issue #160; #169), so that is not the default there.
 */
enum class UiSounds(val key: String) {
    Tv("tv"), Aerial("aerial"), Off("off");

    companion object {
        fun of(key: String?) = entries.firstOrNull { it.key == key }
    }
}

/**
 * How much of the interface's light and motion to draw. Full is the glass panels, a focused tile's
 * sheen, parallax and shadow, and the panel's highest refresh rate. Lite draws the panels in plain
 * dark glass (no offscreen layer per frame), a focused tile without sheen, parallax or shadow, and
 * stays at 60 Hz: for TVs whose GPU cannot keep up (issues #232, #354). Auto is Lite on a low-end
 * TV (DeviceClass) and Full elsewhere.
 */
enum class Effects(val key: String) {
    Auto("auto"), Full("full"), Lite("lite");

    companion object {
        fun of(key: String?) = entries.firstOrNull { it.key == key } ?: Auto
    }
}

/**
 * 24- or 12-hour time. System follows the TV's own setting, and 24 hours where the TV has none: an
 * unset setting means the locale's habit, and zh_CN's is 12-hour, which TV clocks here never show
 * (TCL 65S515D, issue #15).
 */
enum class ClockHours(val key: String) {
    System("system"), H24("24"), H12("12");

    companion object {
        fun of(key: String?) = entries.firstOrNull { it.key == key } ?: System
    }
}

/** Aerial's own preferences. Compose state, written on the main thread only. */
object AerialSettings {
    private const val PREFS = "settings"
    private var started = false
    private lateinit var app: Context

    private var chosenFocusStyle by mutableStateOf(FocusStyle.HighContrast)

    /** The style chosen; always the white frame in Elders mode (Restricted), where it is easiest to see (#969). */
    val focusStyle: FocusStyle get() = if (Restricted.active && Restricted.kind == RestrictedKind.Elders) FocusStyle.HighContrast else chosenFocusStyle
    var livePreviewEnabled by mutableStateOf(true); private set
    /** 启动时是否挂开屏遮罩; 关则冷/热启动直接进桌面。 */
    var splashVeilEnabled by mutableStateOf(true); private set

    /** 直播卡顿自动切换灵敏度: 关闭/低/中/高. 中为默认值. */
    enum class JankSensitivity { Off, Low, Medium, High }
    var jankSensitivity by mutableStateOf(JankSensitivity.Medium); private set

    /** 手机端直播取流来源: Local=手机按本机网络解析; Shared=沿用电视下发的候选. 默认 Local. */
    enum class StreamSource { Local, Shared }
    var streamSource by mutableStateOf(StreamSource.Local); private set

    /**
     * 切源过渡幕布底图: Default=开屏同款烤图(启动画面), 取不到回纯黑;
     * Cover=新源房间封面原图, 封面取不到再退回烤图, 最后纯黑。默认 Default.
     */
    enum class TransitionMode { Default, Cover }
    var transitionMode by mutableStateOf(TransitionMode.Default); private set

    /** 实际生效的过渡幕: 未登录被锁定时一律回默认烤图幕, 不按旧存的 Cover 去取封面幕。 */
    val effectiveTransitionMode: TransitionMode
        get() = if (BiliAccount.loggedIn) transitionMode else TransitionMode.Default

    /**
     * 直播预览视频层: true=SurfaceView(独立视频层硬件直出, 画面更锐, 对齐 BT/官方 PlayerView);
     * false=TextureView(SurfaceTexture 经合成器上屏, 偏柔, 但切源保留末帧纹理无缝、可抓帧垫图)。
     * 默认 SurfaceView; 个别 Amlogic 切源黑屏/遮罩被盖时可切回 TextureView 兜底。
     */
    var surfaceViewRender by mutableStateOf(true); private set


    /**
     * TV inputs the owner took out of the inputs list, by id: ports the firmware lists but the TV
     * does not have (TCL 75V2 lists four HDMI for its two, issue #279), or never uses (#744).
     */
    var hiddenSources by mutableStateOf<Set<String>>(emptySet()); private set

    /**
     * Switch to an input when the device on it switches itself on over HDMI-CEC (CecSwitch, issue
     * #1020). Off unless chosen: a console waking should not take the TV from everyone.
     */
    var cecSwitch by mutableStateOf(false); private set

    /** TV inputs pinned to Home as tiles, by TvInputInfo id. */
    var pinnedSources by mutableStateOf<Set<String>>(emptySet()); private set

    /**
     * The input to open when the TV is switched on (a set-top box, an Apple TV), by TvSource id;
     * null for none. Home still comes back to Aerial. Issue #25.
     */
    var bootSource by mutableStateOf<String?>(null); private set

    /**
     * An app to open when the TV is switched on instead of an input, by package name: a live TV
     * app that plays the last channel. Only one of this and [bootSource] is set.
     */
    var bootApp by mutableStateOf<String?>(null); private set

    /** 触发直播预览的App包名集合, 默认IPTV; 仅第一排聚焦时直播有效 */
    var liveAppPackages by mutableStateOf(setOf("com.jxiptv.softconsole")); private set

    /**
     * Only the top row on Home, low on the screen, so the wallpaper (a family photo) shows above it,
     * as tvOS does under a full-screen top shelf. The rest of the grid is one press down.
     */
    var oneRowHome by mutableStateOf(true); private set

    /**
     * Apps a row on Home: [HOME_COLUMNS], five by default as Aerial always had, six as tvOS 26 lays
     * them out, four for bigger tiles from the sofa. Folders follow it.
     */
    private var chosenColumns by mutableIntStateOf(DEFAULT_HOME_COLUMNS)

    /**
     * 图标形状: 0 横幅 16:9 / 1 圆角方形 squircle / 2 圆形, 对标 HaloTV 6.0。
     * 默认方形, 对齐 halo 桌面截图观感; 旧设备升级时按持久化值还原。
     */
    var iconShape by mutableIntStateOf(1); private set

    /** 图标尺寸预设: 0 小(0.9) / 1 标准(1.0) / 2 大(1.1)。 */
    var dockSize by mutableIntStateOf(DockSize.DEFAULT); private set

    /** The number chosen; [Restricted.COLUMNS] in Kids and Elders mode, for bigger tiles from the sofa. */
    val homeColumns: Int get() = if (Restricted.active) Restricted.COLUMNS else chosenColumns

    /**
     * Home shows only its first this many tiles, for trying a nearly empty Home on a TV that has
     * many apps (ConfigReceiver preview_apps). Kept in memory only: nothing is hidden or moved,
     * and the next start, or 0, shows them all again.
     */
    var previewApps by mutableIntStateOf(0)

    /** In one-row mode, the top of the second row peeking under the first; off hides it until you go down. */
    var peekNextRow by mutableStateOf(true); private set

    /** Interface sounds (system/Sounds), as tvOS plays them on every press. */
    var uiSounds by mutableStateOf(UiSounds.Tv); private set

    /**
     * Aerial 自带按键音的音量, 0..100, 只在 uiSounds == Aerial 时有用。
     * 走自己的音量而不是系统媒体音量: 当贝那一路 sonification 电平固定, TCL 那一路跟着媒体音量,
     * 两台的"最小"完全不一样; 独立一个数, 两台的 0 都真的静、100 都真的响(不受普通音量滑块影响)。
     */
    var keyVolume by mutableIntStateOf(70); private set

    /**
     * 按键音是不是被"静音"了(按 OK 那一下)。和音量 0 不是一回事: 音量 0 只是拨到最小,
     * 界面照样显示 0 和喇叭图标; 静音才换成静音图标、数字写成「静音」。
     */
    var keyVolumeMuted by mutableStateOf(false); private set

    /** 实际按键音的增益: 静音时是 0, 否则跟着音量走。 */
    val keyVolumeGain: Float get() = if (keyVolumeMuted) 0f else keyVolume / 100f

    /**
     * 动态壁纸(航拍 / 自己的视频)要不要出声。壁纸原本一路静音; 打开时放满音量的一半
     * ([WALLPAPER_SOUND_GAIN]), 背景影片不至于盖过直播与界面提示。
     */
    var wallpaperSoundOn by mutableStateOf(false); private set

    /** 壁纸声音增益: 关=0, 开=满音量的二分之一。 */
    val wallpaperSoundGain: Float get() = if (wallpaperSoundOn) WALLPAPER_SOUND_GAIN else 0f

    const val WALLPAPER_SOUND_GAIN = 0.5f

    const val DAY_MINUTES = 1440
    /** The choices for [photoMinutes]: a day, an hour, 15, 5 and 1 minutes. */
    val PHOTO_MINUTES = listOf(DAY_MINUTES, 60, 15, 5, 1)

    /**
     * Home's apps stay where they are: holding OK or Menu on one opens no menu, so nothing gets
     * moved, hidden, put in a folder or uninstalled by a stray press (issues #717 #1013 #1106).
     * Unlocking asks for the parental PIN when one is set.
     */
    var homeLocked by mutableStateOf(false); private set

    /** The Liquid Glass plate under the top row; some prefer the apps straight on the wallpaper (#151). */
    var homePlate by mutableStateOf(true); private set

    /** The clock, with the date and weather, in the top right instead of the top left. */
    var clockRight by mutableStateOf(false); private set

    /** The date and weather over a big clock above the top row, instead of one small line in the corner. */
    var largeClock by mutableStateOf(false); private set

    /**
     * How often "My Photos, in turn" moves to the next photo, in minutes; a day (1440) unless the
     * owner chose shorter, for a home that wants Home to be a slideshow (issue #1314).
     */
    var photoMinutes by mutableIntStateOf(DAY_MINUTES); private set

    /** 24- or 12-hour time, or as the TV is set (issues #1324 #1044). */
    var clockHours by mutableStateOf(ClockHours.System); private set

    /**
     * The moving wallpaper (aerial films, the owner's own videos) plays on the top row whatever the
     * keys do, under a little shade, rather than only once Home has sat still (issues #360, #456).
     * The grid below and panels still stop it: they cover it.
     */
    var wallpaperAlwaysMoves by mutableStateOf(false); private set

    /** The weather beside the clock; off for those who want the time alone (issue #472). */
    var showWeather by mutableStateOf(true); private set

    /**
     * The time over Aerial's aerial and photo screensavers (issue #240: TCL's firmware puts its own
     * clock over the system screensaver). The clock screensaver is the clock and keeps it.
     */
    var screensaverClock by mutableStateOf(true); private set

    /** The place name (or the daily picture's title) bottom left over the aerial and photo screensavers. */
    var screensaverCaption by mutableStateOf(true); private set

    /** Every app's name under its tile, not only the focused one's (issue #28), the top row's on the glass plate too. */
    private var chosenAllNames by mutableStateOf(false)

    /** As chosen; always every name in Elders mode (Restricted). */
    val showAllNames: Boolean get() = chosenAllNames || (Restricted.active && Restricted.kind == RestrictedKind.Elders)

    /** Back on Home's top row starts the screensaver, as on tvOS; off for homes where it gets pressed by accident (issue #94). */
    var backStartsScreensaver by mutableStateOf(true); private set

    /**
     * Parental PIN (issue #10): asked before TV settings open and before hidden apps come back.
     * Kept as a SHA-256 hash. One right entry holds for a while, until Home is pressed, Aerial
     * leaves the screen or the screensaver starts.
     */
    var pinSet by mutableStateOf(false); private set

    /**
     * The PIN is four presses of the arrow keys rather than four digits: quicker on a remote with
     * no number keys, and a child watching sees nothing on screen to copy (issue #368).
     */
    var pinArrows by mutableStateOf(false); private set
    private var pinHash: String? = null
    private var unlockedUntil = 0L
    private const val UNLOCK_MS = 10 * 60 * 1000L

    /**
     * Minutes of no input on Home before Aerial's screensaver starts (issue #66). The firmware's own
     * screensaver still caps it: Aerial starts just ahead of that one, see MainActivity.
     * [NEVER] starts none, and switches off the system's while that is Aerial's (issue #333).
     */
    var screensaverMinutes by mutableStateOf(DEFAULT_SCREENSAVER_MINUTES); private set

    const val NEVER = 0

    val screensaverChoices = listOf(2, 5, 10, 20, NEVER)

    /** Which of Apple's files the aerial screensaver plays; Auto is the best this TV decodes (issues #198, #217). */
    var aerialQuality by mutableStateOf(AerialQuality.Auto); private set

    var effects by mutableStateOf(Effects.Auto); private set

    // ---- 弹幕偏好 ----
    /** 弹幕总开关; 默认关, 不打扰观看。 */
    var danmakuOn by mutableStateOf(false); private set
    /** 自动沉浸: 无操作 10 秒自动隐藏一级/二级 UI; 默认开, 沿用原行为。 */
    var autoImmersiveOn by mutableStateOf(true); private set
    /** 速度档: 1极慢 2较慢 3适中 4较快 5极快, 默认 3。 */
    var danmakuSpeed by mutableIntStateOf(3); private set
    /** 不透明度: 20~100(%), 默认 80。 */
    var danmakuOpacity by mutableIntStateOf(80); private set
    /** 字号: 50~200(%), 默认 100。 */
    var danmakuFont by mutableIntStateOf(100); private set
    /** 显示区域: 10/25/50/75/100(%), 弹幕垂直占比, 默认 25。 */
    var danmakuArea by mutableIntStateOf(25); private set
    /** 屏蔽顶部弹幕。 */
    var danmakuBlockTop by mutableStateOf(false); private set
    /** 屏蔽底部弹幕。 */
    var danmakuBlockBottom by mutableStateOf(false); private set
    /** 屏蔽彩色弹幕。 */
    var danmakuBlockColor by mutableStateOf(false); private set
    /** 自定义屏蔽词(命中即屏蔽)。 */
    var danmakuBlockWords by mutableStateOf<Set<String>>(emptySet()); private set

    /** This TV counts as low-end for [Effects.Auto]; see DeviceClass. */
    var lowEnd = false; private set

    /** Draw the lighter interface (see [Effects]). */
    val lite: Boolean get() = effects == Effects.Lite || (effects == Effects.Auto && lowEnd)
    private const val DEFAULT_SCREENSAVER_MINUTES = 5

    val HOME_COLUMNS get() = DockSize.columns(iconShape)
    private const val DEFAULT_HOME_COLUMNS = 5

    fun init(context: Context) {
        if (started) return
        started = true
        app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        chosenFocusStyle = FocusStyle.of(prefs.getString("focus_style", null))
        pinnedSources = prefs.getStringSet("pinned_sources", null)?.toSet() ?: emptySet()
        hiddenSources = prefs.getStringSet("hidden_sources", null)?.toSet() ?: emptySet()
        cecSwitch = prefs.getBoolean("cec_switch", false)
        bootSource = prefs.getString("boot_source", null)
        bootApp = prefs.getString("boot_app", null)
        liveAppPackages = prefs.getStringSet("live_app_packages", setOf("com.jxiptv.softconsole")) ?: setOf("com.jxiptv.softconsole")
        pinHash = prefs.getString("pin_hash", null)
        pinSet = pinHash != null
        pinArrows = prefs.getBoolean("pin_arrows", false)
        oneRowHome = prefs.getBoolean("one_row_home", true)
        peekNextRow = prefs.getBoolean("peek_next_row", true)
        chosenColumns = prefs.getInt("home_columns", DEFAULT_HOME_COLUMNS).takeIf { it in HOME_COLUMNS } ?: DEFAULT_HOME_COLUMNS
        iconShape = DockSize.normalizeShape(prefs.getInt("icon_shape", 1))
        dockSize = DockSize.normalize(prefs.getInt("dock_size", DockSize.DEFAULT))
        // 时钟选项已从设置中移除: 一律小、左上。旧设备上可能存过大/右上, 这里强制覆盖,
        // 否则升级后还是按旧值渲染。
        clockRight = false
        largeClock = false
        clockHours = ClockHours.of(prefs.getString("clock_hours", null))
        homeLocked = prefs.getBoolean("home_locked", false)
        photoMinutes = prefs.getInt("photo_minutes", DAY_MINUTES).takeIf { it in 1..DAY_MINUTES } ?: DAY_MINUTES
        homePlate = prefs.getBoolean("home_plate", true)
        chosenAllNames = prefs.getBoolean("show_all_names", false)
        wallpaperAlwaysMoves = prefs.getBoolean("wallpaper_always_moves", false)
        showWeather = prefs.getBoolean("show_weather", true)
        livePreviewEnabled = prefs.getBoolean("live_preview", true)
        splashVeilEnabled = prefs.getBoolean("splash_veil", true)
        jankSensitivity = runCatching { JankSensitivity.valueOf(prefs.getString("jank_sensitivity", null) ?: "Medium") }.getOrDefault(JankSensitivity.Medium)
        streamSource = runCatching { StreamSource.valueOf(prefs.getString("live_stream_source", null) ?: "Local") }.getOrDefault(StreamSource.Local)
        surfaceViewRender = prefs.getBoolean("surface_view_render", true)
        transitionMode = runCatching { TransitionMode.valueOf(prefs.getString("live_transition", null) ?: "Default") }.getOrDefault(TransitionMode.Default)
        screensaverClock = prefs.getBoolean("screensaver_clock", true)
        screensaverCaption = prefs.getBoolean("screensaver_caption", true)
        // Before 1.28 this was on or off; on meant whichever sounds Aerial played.
        // 未手动选择时默认走 Aerial 自带音效: Tv 系统音效电平跟随系统/媒体音量
        // (TCL 那一路会跟着普通音量滑块变), 自带 SoundPool 只认独立按键音量档, 与当贝一致;
        // 想要电视原生菜单音效的, 仍可在外观与声音里手动切到 Tv。
        uiSounds = UiSounds.of(prefs.getString("ui_sounds_kind", null)) ?: when {
            !prefs.getBoolean("ui_sounds", true) -> UiSounds.Off
            else -> UiSounds.Aerial
        }
        keyVolume = prefs.getInt("key_volume", 70).coerceIn(0, 100)
        keyVolumeMuted = prefs.getBoolean("key_volume_muted", false)
        backStartsScreensaver = prefs.getBoolean("back_starts_screensaver", true)
        screensaverMinutes = prefs.getInt("screensaver_minutes", DEFAULT_SCREENSAVER_MINUTES)
        aerialQuality = AerialQuality.of(prefs.getString("aerial_quality", null))
        effects = Effects.of(prefs.getString("effects", null))
        danmakuOn = prefs.getBoolean("danmaku_on", false)
        autoImmersiveOn = prefs.getBoolean("auto_immersive_on", true)
        wallpaperSoundOn = prefs.getBoolean("wallpaper_sound", false)
        // 旧版 1~3 档位迁移到新值域: 速度 1/2/3→1/3/5, 透明度 1/2/3→55/80/100, 字号 1/2/3→70/100/130。
        danmakuSpeed = run { val v = prefs.getInt("danmaku_speed", 3); if (v <= 3) when (v) { 1 -> 1; 2 -> 3; 3 -> 5; else -> 3 } else v.coerceIn(1, 5) }
        danmakuOpacity = run { val v = prefs.getInt("danmaku_opacity", 80); if (v < 20) when (v) { 1 -> 55; 2 -> 80; 3 -> 100; else -> 80 } else v.coerceIn(20, 100) }
        danmakuFont = run { val v = prefs.getInt("danmaku_font", 100); if (v < 50) when (v) { 1 -> 70; 2 -> 100; 3 -> 130; else -> 100 } else v.coerceIn(50, 200) }
        danmakuArea = prefs.getInt("danmaku_area", 25).coerceIn(10, 100)
        danmakuBlockTop = prefs.getBoolean("danmaku_block_top", false)
        danmakuBlockBottom = prefs.getBoolean("danmaku_block_bottom", false)
        danmakuBlockColor = prefs.getBoolean("danmaku_block_color", false)
        danmakuBlockWords = prefs.getStringSet("danmaku_block_words", emptySet()) ?: emptySet()
        lowEnd = DeviceClass.lowEnd(app)
    }

    fun chooseBootSource(id: String?) {
        bootSource = id
        bootApp = null
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putString("boot_source", id).remove("boot_app") }
    }

    fun chooseBootApp(pkg: String?) {
        bootApp = pkg
        bootSource = null
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putString("boot_app", pkg).remove("boot_source") }
    }

    /** 返回操作后的新集合(用于toast判断是添加还是移除) */
    fun toggleLiveApp(pkg: String): Set<String> {
        val next = if (pkg in liveAppPackages) liveAppPackages - pkg else liveAppPackages + pkg
        liveAppPackages = next
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putStringSet("live_app_packages", next) }
        return next
    }

    /** Something opens when the TV is switched on. */
    val hasBootTarget: Boolean get() = bootSource != null || bootApp != null

    val locked: Boolean get() = pinSet && SystemClock.elapsedRealtime() > unlockedUntil

    fun unlock(pin: String): Boolean {
        if (hash(pin) != pinHash) return false
        unlockedUntil = SystemClock.elapsedRealtime() + UNLOCK_MS
        return true
    }

    fun relock() { unlockedUntil = 0L }

    /** Whether [pin] is the PIN, without unlocking anything: for leaving Kids mode and its time limits. */
    fun pinMatches(pin: String): Boolean = pinHash != null && hash(pin) == pinHash

    /** Sets the PIN, digits or [arrows] (U, D, L, R), or turns it off with null. */
    fun choosePin(pin: String?, arrows: Boolean = false) {
        pinHash = pin?.let(::hash)
        pinSet = pinHash != null
        pinArrows = pin != null && arrows
        // Locked from the start: a parent who sets the PIN and hands the remote over expects it
        // to hold at once, not after the next Home press (issue #718).
        unlockedUntil = 0L
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putString("pin_hash", pinHash); putBoolean("pin_arrows", pinArrows) }
    }

    private fun hash(pin: String): String =
        MessageDigest.getInstance("SHA-256").digest("aerial:$pin".toByteArray()).joinToString("") { "%02x".format(it) }

    fun chooseOneRowHome(on: Boolean) {
        oneRowHome = on
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putBoolean("one_row_home", on) }
    }

    fun chooseHomeColumns(columns: Int) {
        if (columns !in HOME_COLUMNS) return
        chosenColumns = columns
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putInt("home_columns", columns) }
    }

    fun chooseIconShape(shape: Int) {
        if (!DockSize.valid(shape) || iconShape == shape) return
        iconShape = shape
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putInt("icon_shape", shape) }
    }

    fun chooseDockSize(size: Int) {
        if (!DockSize.valid(size) || dockSize == size) return
        dockSize = size
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putInt("dock_size", size) }
    }

    fun choosePeekNextRow(on: Boolean) {
        peekNextRow = on
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putBoolean("peek_next_row", on) }
    }

    fun chooseUiSounds(kind: UiSounds) {
        uiSounds = kind
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putString("ui_sounds_kind", kind.key) }
    }

    fun chooseKeyVolume(volume: Int) {
        val level = volume.coerceIn(0, 100)
        keyVolume = level
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putInt("key_volume", level) }
    }

    /** 按键音的静音开关: 只改"静音"这个状态, 音量那个数原样保留。 */
    fun chooseKeyVolumeMuted(muted: Boolean) {
        keyVolumeMuted = muted
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putBoolean("key_volume_muted", muted) }
    }

    /** 动态壁纸出声开关: 写入偏好; 已在播的壁纸播放器由各自的 effect 跟随增益同步。 */
    fun chooseWallpaperSound(on: Boolean) {
        wallpaperSoundOn = on
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putBoolean("wallpaper_sound", on) }
    }

    fun chooseHomePlate(on: Boolean) {
        homePlate = on
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putBoolean("home_plate", on) }
    }

    fun chooseClockRight(on: Boolean) {
        clockRight = on
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putBoolean("clock_right", on) }
    }

    fun chooseLargeClock(on: Boolean) {
        largeClock = on
        if (!on && clockRight) {
            clockRight = false
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putBoolean("clock_right", false) }
        }
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putBoolean("large_clock", on) }
    }

    fun choosePhotoMinutes(minutes: Int) {
        // 预设档之外允许手机端填自定义分钟, 仍夹在 1 天以内; 电视面板只显示不可改。
        photoMinutes = minutes.coerceIn(1, DAY_MINUTES)
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putInt("photo_minutes", photoMinutes) }
    }

    fun chooseHomeLocked(on: Boolean) {
        homeLocked = on
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putBoolean("home_locked", on) }
    }

    fun chooseClockHours(hours: ClockHours) {
        clockHours = hours
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putString("clock_hours", hours.key) }
    }

    fun chooseShowAllNames(on: Boolean) {
        chosenAllNames = on
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putBoolean("show_all_names", on) }
    }

    fun chooseWallpaperAlwaysMoves(on: Boolean) {
        wallpaperAlwaysMoves = on
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putBoolean("wallpaper_always_moves", on) }
    }

    fun chooseShowWeather(on: Boolean) {
        showWeather = on
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putBoolean("show_weather", on) }
    }

    fun chooseLivePreview(on: Boolean) {
    livePreviewEnabled = on
    app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putBoolean("live_preview", on) }
    }

    fun chooseSplashVeil(on: Boolean) {
        splashVeilEnabled = on
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putBoolean("splash_veil", on) }
    }

    /**
     * 全局兜底画质档对应的请求 qn: 全局开关已从界面移除, 没在菜单里单独选过画质的台,
     * 兜底不指定档(qn=0), 由接口返回最高清晰度, 不再压到 1080p。
     */
    fun liveQualityQn(): Int = 0

    /** 单个直播台记忆的目标 qn; -1 表示跟随全局档。 */
    fun liveQn(sourceId: String): Int =
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("live_qn_$sourceId", -1)

    fun chooseLiveQn(sourceId: String, qn: Int) {
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            if (qn < 0) remove("live_qn_$sourceId") else putInt("live_qn_$sourceId", qn)
        }
    }

    /** 取流实际用的 qn: 台偏好优先, 否则回退全局档。 */
    fun effectiveLiveQn(sourceId: String): Int =
        liveQn(sourceId).takeIf { it >= 0 } ?: liveQualityQn()

    fun chooseJankSensitivity(s: JankSensitivity) {
        jankSensitivity = s
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putString("jank_sensitivity", s.name) }
    }

    fun chooseStreamSource(s: StreamSource) {
        streamSource = s
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putString("live_stream_source", s.name) }
    }

    fun chooseTransitionMode(m: TransitionMode) {
        transitionMode = m
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putString("live_transition", m.name) }
    }

    fun chooseSurfaceViewRender(on: Boolean) {
        surfaceViewRender = on
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putBoolean("surface_view_render", on) }
    }

    fun chooseScreensaverClock(on: Boolean) {
        screensaverClock = on
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putBoolean("screensaver_clock", on) }
    }

    fun chooseScreensaverCaption(on: Boolean) {
        screensaverCaption = on
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putBoolean("screensaver_caption", on) }
    }

    fun chooseBackStartsScreensaver(on: Boolean) {
        backStartsScreensaver = on
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putBoolean("back_starts_screensaver", on) }
    }

    fun chooseAerialQuality(quality: AerialQuality) {
        aerialQuality = quality
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putString("aerial_quality", quality.key) }
    }

    fun chooseScreensaverMinutes(minutes: Int) {
        screensaverMinutes = minutes
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putInt("screensaver_minutes", minutes) }
        GuardSetup.setSystemScreensaverOff(app, minutes == NEVER)
    }

    fun chooseCecSwitch(on: Boolean) {
        cecSwitch = on
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putBoolean("cec_switch", on) }
    }

    fun setSourceHidden(inputId: String, hidden: Boolean) {
        hiddenSources = if (hidden) hiddenSources + inputId else hiddenSources - inputId
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putStringSet("hidden_sources", hiddenSources) }
    }

    fun setPinned(inputId: String, pinned: Boolean) {
        pinnedSources = if (pinned) pinnedSources + inputId else pinnedSources - inputId
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putStringSet("pinned_sources", pinnedSources) }
    }


    fun chooseEffects(choice: Effects) {
        effects = choice
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putString("effects", choice.key) }
    }

    fun chooseFocusStyle(style: FocusStyle) {
        chosenFocusStyle = style
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putString("focus_style", style.key) }
    }

    // ---- 弹幕偏好 setter ----
    // 弹幕项走同步 commit 落盘: 手机端高频调节/进程易被回收, apply 的异步掉盘窗口内被杀会丢设置。
    fun chooseDanmakuOn(on: Boolean) {
        danmakuOn = on
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit(commit = true) { putBoolean("danmaku_on", on) }
    }

    fun chooseAutoImmersiveOn(on: Boolean) {
        autoImmersiveOn = on
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit(commit = true) { putBoolean("auto_immersive_on", on) }
    }

    fun chooseDanmakuSpeed(v: Int) {
        danmakuSpeed = v.coerceIn(1, 5)
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit(commit = true) { putInt("danmaku_speed", danmakuSpeed) }
    }

    fun chooseDanmakuOpacity(v: Int) {
        danmakuOpacity = v.coerceIn(20, 100)
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit(commit = true) { putInt("danmaku_opacity", danmakuOpacity) }
    }

    fun chooseDanmakuFont(v: Int) {
        danmakuFont = v.coerceIn(50, 200)
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit(commit = true) { putInt("danmaku_font", danmakuFont) }
    }

    fun chooseDanmakuArea(v: Int) {
        danmakuArea = v.coerceIn(10, 100)
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit(commit = true) { putInt("danmaku_area", danmakuArea) }
    }

    fun chooseDanmakuBlockTop(on: Boolean) {
        danmakuBlockTop = on
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit(commit = true) { putBoolean("danmaku_block_top", on) }
    }

    fun chooseDanmakuBlockBottom(on: Boolean) {
        danmakuBlockBottom = on
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit(commit = true) { putBoolean("danmaku_block_bottom", on) }
    }

    /** 屏蔽四态单选: 一次写定顶部/底部两路是否屏蔽。 */
    fun chooseDanmakuBlock(top: Boolean, bottom: Boolean) {
        danmakuBlockTop = top
        danmakuBlockBottom = bottom
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit(commit = true) {
            putBoolean("danmaku_block_top", top)
            putBoolean("danmaku_block_bottom", bottom)
        }
    }

    fun chooseDanmakuBlockColor(on: Boolean) {
        danmakuBlockColor = on
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit(commit = true) { putBoolean("danmaku_block_color", on) }
    }

    fun chooseDanmakuBlockWords(words: Set<String>) {
        danmakuBlockWords = words
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit(commit = true) { putStringSet("danmaku_block_words", words) }
    }

}
