package app.orchard.tv

import android.app.Application
import app.orchard.tv.apps.BiliAccount
import app.orchard.tv.system.DiagLog

/**
 * 进程起来的第一件事: 初始化日志。
 *
 * 之前最早的日志是 MainActivity.startReal 里的 "onCreate", 也就是窗口已经在建的时候。开机冷启动
 * 那一两秒(壁纸还没画、遮罩还没上)完全落在窗口之外, 正是"闪一下壁纸"发生的位置, 于是诊断里
 * 永远缺这一段。放到 Application 里就能把它接上, 顺带记下进程名 —— 主进程和守卫进程各记一笔。
 */
class AerialApp : Application() {
    override fun onCreate() {
        super.onCreate()
        DiagLog.init(this)
        // 登录态要在任何进程入口(含无障碍/后台服务拉起、不经 MainActivity)就从 prefs 载入内存,
        // 否则取流 cookieHeader 读到的是 null 内存态, 已登录也会被当匿名访客压到超清 720p。
        BiliAccount.init(this)
        val name = if (android.os.Build.VERSION.SDK_INT >= 28) {
            runCatching { getProcessName() }.getOrNull()
        } else null
        DiagLog.i("进程启动 ${name ?: "?"}(pid ${android.os.Process.myPid()})")
        // 进程一起来就把 sync 账户那条备胎搭一次, 否则只有开机广播或 sync 触发时才轮到它。
        Thread {
            runCatching { app.orchard.tv.guard.RevivalSync.ensure(this) }
                .onFailure { DiagLog.e("复活: sync 账户准备失败", it) }
        }.apply { this.name = "revival-sync-setup"; isDaemon = true }.start()
        // 私有目录兜底清理: 照片超量/超龄、孤立上传图, 后台跑不卡启动。
        Thread {
            runCatching { app.orchard.tv.system.StorageTrim.run(this) }
        }.apply { this.name = "storage-trim"; isDaemon = true }.start()
        // 6.67 起的存量片补降档: 6.67 之前上传的片也按本机硬件转成放得动的规格, 转好原地替换。
        // 后台低优先级、一片一片来, 不挡启动; 已达标/已转过/试过三次仍失败的片直接跳过。
        Thread {
            runCatching { app.orchard.tv.wallpaper.FilmOptimizer.migrate(this) }
        }.apply { this.name = "film-optimize-migrate"; isDaemon = true }.start()
    }
}
