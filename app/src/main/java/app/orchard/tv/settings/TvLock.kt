package app.orchard.tv.settings

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit

/**
 * 电视锁定: 家长从手机端一键锁死桌面。TV 端不提供任何退出/验密入口, 只能由手机端验过家长密码后解除。
 *
 * 与儿童/长辈模式([Restricted])相互独立、可共存: 这里不读 allowed 名单、不做时长统计, 只在桌面盖一层
 * 全拦截遮罩; 持久化在独立 prefs, 重启/息屏后仍保持锁定。
 */
object TvLock {
    private const val PREFS = "tv_lock"
    private var started = false
    private lateinit var app: Context

    /** 已锁定: 桌面网格、胶囊、直播预览与遥控器按键全部被遮罩拦下。 */
    var locked by mutableStateOf(false); private set

    fun init(context: Context) {
        if (started) return
        started = true
        app = context.applicationContext
        locked = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("locked", false)
    }

    /** 锁定或解除; 调用方在主线程执行。 */
    fun set(on: Boolean) {
        locked = on
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putBoolean("locked", on) }
    }
}
