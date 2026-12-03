package app.orchard.tv.system

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.SoundPool
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import app.orchard.tv.R
import app.orchard.tv.settings.AerialSettings
import app.orchard.tv.settings.UiSounds

/**
 * Interface sounds, as tvOS plays them: a tick when focus moves or a slider steps, a click on
 * select and on a long press, one on Back, a bump at the edge of the grid or a slider.
 *
 * Two sets, chosen in Personalization: the TV's own sound effects (AudioManager.playSoundEffect),
 * so each TV sounds as its own menus do, which the system's key sound switch also silences (the
 * Xiaomi MFTR0 plays Android TV's android_TV_scroll_* and android_TV_select); or Aerial's own
 * (tools/make-sounds.py before 1.27), for TVs that ship with key sounds off (#169).
 *
 * Focus sounds play only for a move the remote asked for: focus that lands somewhere because a
 * panel opened or Home reset is silent, as on tvOS. One tick per key press, however many controls
 * see focus change on the way.
 */
object Sounds {
    private var audio: AudioManager? = null
    private var app: Context? = null
    private var pool: SoundPool? = null
    private var move = 0
    private var select = 0
    private var back = 0
    private var limit = 0
    private var lastDpadAt = 0L
    private var lastMove = AudioManager.FX_FOCUS_NAVIGATION_DOWN
    private var tickedFor = -1L
    private var lastStreamLog = 0L

    fun init(context: Context) {
        if (audio == null) audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (app == null) app = context.applicationContext
        // 排查 TCL 按键音跟着媒体滑块联动: 先把设备、音效模式和各系统流电平记下来, 对照当贝基线。
        DiagLog.i("音效初始化 设备=${Build.MANUFACTURER}/${Build.BRAND}/${Build.MODEL} 模式=${AerialSettings.uiSounds} ${streamSnapshot()}")
        prepare()
    }

    /** 各候选流的 当前电平/上限/静音态 + 系统音效开关, 用来判断 SoundPool 那路被并进了哪条流。 */
    private fun streamSnapshot(): String {
        val am = audio ?: return "am=?"
        fun line(type: Int, name: String) = runCatching {
            val max = am.getStreamMaxVolume(type)
            val level = am.getStreamVolume(type)
            val mute = if (Build.VERSION.SDK_INT >= 23) am.isStreamMute(type) else false
            "$name=$level/$max${if (mute) "(mute)" else ""}"
        }.getOrDefault("$name=?")
        val eff = runCatching {
            Settings.System.getInt(app!!.contentResolver, Settings.System.SOUND_EFFECTS_ENABLED, 1) != 0
        }.getOrDefault(true)
        return "${line(AudioManager.STREAM_MUSIC, "MUSIC")} ${line(AudioManager.STREAM_SYSTEM, "SYSTEM")} ${line(AudioManager.STREAM_NOTIFICATION, "NOTIF")} 音效开关=$eff"
    }

    /** Loads Aerial's own set ahead of the first press when it is the one chosen; loading takes a moment. */
    fun prepare() {
        if (AerialSettings.uiSounds == UiSounds.Aerial) ownPool()
    }

    /** Aerial's own set, loaded the first time it is needed. */
    private fun ownPool(): SoundPool? {
        pool?.let { return it }
        val context = app ?: return null
        // TCL dumpsys audio 实测: 我们的 SoundPool(piid 对应本 App)attr 仍是
        // USAGE_ASSISTANCE_SONIFICATION, setLegacyStreamType 不改变服务端记录的 usage, 路由只认 usage;
        // 该 ROM 把 sonification 并进了媒体流, 按键音随媒体滑块走。改用 USAGE_NOTIFICATION 走独立通知流
        // (标准映射 STREAM_NOTIFICATION), 与媒体音量解耦; legacyStreamType 同步指通知流作兼容兜底。
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .setLegacyStreamType(AudioManager.STREAM_NOTIFICATION)
            .build()
        return SoundPool.Builder().setMaxStreams(3).setAudioAttributes(attrs).build().also {
            move = it.load(context, R.raw.ui_move, 1)
            select = it.load(context, R.raw.ui_select, 1)
            back = it.load(context, R.raw.ui_back, 1)
            limit = it.load(context, R.raw.ui_limit, 1)
            pool = it
        }
    }

    /** Every key the activity sees, before Compose does. */
    fun onKey(event: KeyEvent) {
        if (event.action != KeyEvent.ACTION_DOWN) return
        val move = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> AudioManager.FX_FOCUS_NAVIGATION_UP
            KeyEvent.KEYCODE_DPAD_DOWN -> AudioManager.FX_FOCUS_NAVIGATION_DOWN
            KeyEvent.KEYCODE_DPAD_LEFT -> AudioManager.FX_FOCUS_NAVIGATION_LEFT
            KeyEvent.KEYCODE_DPAD_RIGHT -> AudioManager.FX_FOCUS_NAVIGATION_RIGHT
            KeyEvent.KEYCODE_BACK -> {
                if (event.repeatCount == 0) play(if (Build.VERSION.SDK_INT >= 33) AudioManager.FX_BACK else AudioManager.FX_KEY_CLICK, Kind.Back)
                return
            }
            else -> return
        }
        lastDpadAt = event.eventTime
        lastMove = move
    }

    /** A control took focus. */
    fun focusMoved() {
        val at = lastDpadAt
        if (at == tickedFor || SystemClock.uptimeMillis() - at > 250) return
        tickedFor = at
        play(lastMove, Kind.Move)
    }

    /** A D-pad press that had nowhere to go. */
    fun limit() {
        tickedFor = lastDpadAt
        play(AudioManager.FX_KEYPRESS_INVALID, Kind.Limit)
    }

    fun select() = play(AudioManager.FX_KEY_CLICK, Kind.Select)

    /** A slider moved one step (volume, brightness). */
    fun step() = play(lastMove, Kind.Move)

    private enum class Kind { Move, Select, Back, Limit }

    /**
     * The volume form, with the key sound switch checked here as the one-argument form does: Hisense
     * VIDAA_TV (MT9653, Android 11) changed that one to take only its own effects (10 to 18), so the
     * standard ones played nothing (issue #262). -1 is the volume the one-argument form uses.
     */
    private fun playTvEffect(effect: Int) {
        val context = app ?: return
        val on = runCatching { Settings.System.getInt(context.contentResolver, Settings.System.SOUND_EFFECTS_ENABLED, 1) != 0 }
            .getOrDefault(true)
        if (on) audio?.playSoundEffect(effect, -1f)
    }

    private fun play(effect: Int, kind: Kind) {
        when (AerialSettings.uiSounds) {
            UiSounds.Off -> Unit
            UiSounds.Tv -> playTvEffect(effect)
            UiSounds.Aerial -> {
                val p = ownPool() ?: return
                val (id, volume) = when (kind) {
                    Kind.Move -> move to 0.7f
                    Kind.Select -> select to 1f
                    Kind.Back -> back to 0.9f
                    Kind.Limit -> limit to 0.9f
                }
                // 自带按键音只认「按键音量」这一档: 0 真的静、100 真的响, 和普通音量滑块无关。
                // 以前乘的是媒体音量 —— TCL 那路跟着媒体走、当贝那路电平固定, 两台机器的表现对不上。
                // 静音是一档独立状态: 静音时彻底不出声, 音量 0 时也按 0 算。
                val gain = AerialSettings.keyVolumeGain.coerceIn(0f, 1f)
                if (id != 0 && gain > 0f) {
                    val now = SystemClock.uptimeMillis()
                    if (now - lastStreamLog > 3000) {
                        lastStreamLog = now
                        DiagLog.i("按键音 Aerial ${streamSnapshot()}")
                    }
                    p.play(id, volume * gain, volume * gain, 1, 0, 1f)
                }
            }
        }
    }
}
