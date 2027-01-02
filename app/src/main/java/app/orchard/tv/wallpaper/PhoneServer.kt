package app.orchard.tv.wallpaper

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Log
import androidx.core.content.getSystemService
import app.orchard.tv.apps.AppCatalog
import app.orchard.tv.apps.FOLDER_KEY_PREFIX
import app.orchard.tv.apps.AppEntry
import app.orchard.tv.apps.AppNames
import app.orchard.tv.apps.BiliAccount
import app.orchard.tv.apps.BiliLiveApi
import app.orchard.tv.apps.BiliLogin
import app.orchard.tv.apps.BiliLoginState
import app.orchard.tv.apps.danmaku.DanmakuApi
import app.orchard.tv.apps.danmaku.SendResult
import app.orchard.tv.apps.danmaku.httpsUrl
import app.orchard.tv.apps.CustomIcons
import app.orchard.tv.apps.IconLibrary
import app.orchard.tv.apps.LiveQualityOptions
import app.orchard.tv.apps.LiveStreamShare
import app.orchard.tv.apps.SourceDevice
import app.orchard.tv.apps.SourceLooks
import app.orchard.tv.apps.TileArtFactory
import app.orchard.tv.HomeViewModel
import app.orchard.tv.isBilibiliUrl
import app.orchard.tv.settings.AerialSettings
import app.orchard.tv.settings.KidsLock
import app.orchard.tv.settings.Restricted
import app.orchard.tv.settings.RestrictedKind
import app.orchard.tv.settings.RestrictedRules
import app.orchard.tv.settings.TvLock
import app.orchard.tv.guard.HomeGuardService
import app.orchard.tv.guard.KidsWatch
import android.os.SystemClock
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.KeyStore
import app.orchard.tv.system.Diagnostics
import app.orchard.tv.system.DiagLog
import app.orchard.tv.system.currentNetwork
import app.orchard.tv.settings.FocusStyle
import app.orchard.tv.weather.Weather
import androidx.core.graphics.createBitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import fi.iki.elonen.NanoHTTPD
import app.orchard.tv.update.Updates
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.SequenceInputStream
import java.net.Inet4Address
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.util.Collections

/**
 * The page a phone opens after scanning the TV's QR code: choose a wallpaper and the screensaver,
 * send photos, give an app's tile a picture of one's own, and name the weather's city. Choosing
 * pictures or typing a place with a remote is slow; with a phone it is not.
 *
 * It listens on the local network while Aerial runs (see [listen]), and every address carries a
 * The page is open to anyone on the local network: the address is just the TV's ip and port.
 */
class PhoneServer private constructor(private val context: Context, private val token: String, port: Int = PORT) : NanoHTTPD(port) {
    @Volatile var isSecure = false
    // 内置直播图标解码压缩后的字节缓存: 固定资源, 只在首次解码压缩一次, 之后直出字节, 免得每次进直播网格都重复解码。
    private val liveIconCache = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()
    // 卡片封面压缩字节缓存: 同一渲染结果重复请求不再重复解码/裁剪/JPEG 编码; LRU 淘汰, 上限 48 张。
    private val tileCache = java.util.Collections.synchronizedMap(LinkedHashMap<String, ByteArray>(48, 0.75f, true))
    // HD 大图(手机 hero)压缩字节缓存: 大帧解码最贵, 同一会话内重复进 hero 不再重新抽帧; 上限 3 张。
    private val thumbHDCache = java.util.Collections.synchronizedMap(LinkedHashMap<String, ByteArray>(3, 0.75f, true))
    // 上一次报上来的手机页版本: 同版本只记一条, 免得每 1.5 秒的轮询都把日志刷满。
    @Volatile private var lastPageVersion = -1
    var httpsError: String? = null

    override fun serve(session: IHTTPSession): Response {
        // No token any more: the page answers on "/" so the address is just ip:port. The old
        // /<token>/ form is still accepted, for bookmarks made before this change.
        val prefix = "/$token"
        val uri = session.uri
        // 页面路径里带版本号(/v<versionCode>/), 地址一升级就变。
        // 6.2~6.5 连着四版都栽在同一件事上: 手机浏览器把 index.html 当文档缓存住, 电视换了版本,
        // 旧页面的 location.reload() 在后台标签页被浏览器挂起(日志里 mismatch 打了, 却一次 GET / 都没有),
        // 于是永远停在上一版的 HTML 上 —— 连"修这个毛病"的代码本身都加载不到。缓存是按 URL 存的,
        // 换 URL 是唯一不依赖浏览器配合的破法。这里把版本前缀剥掉再路由, 页面和 API 共用一套处理。
        val path = uri.removePrefix(prefix).replaceFirst(Regex("""^/v\d+(?=/|$)"""), "").ifEmpty { "/" }
        return runCatching {
            if (session.method == Method.GET && (path == "/" || path == "/api/state" || path == "/api/prefs" || path == "/api/saver")) {
                app.orchard.tv.system.DiagLog.i("手机首屏请求: GET $path")
            }
            if (session.method == Method.POST) {
                app.orchard.tv.system.DiagLog.i("手机请求: POST $path")
            }
            // In Kids and Elders mode the page changes nothing without the parental PIN: anyone on
            // the network with the address (a child with a phone) could otherwise undo the mode.
            // The page sends it with each change once it is entered (header X-Aerial-Pin).
            // Turning the TV off undoes nothing, and is what a parent away from it may want most.
            if (session.method == Method.POST && path != "/api/kids/unlock" && path != "/api/power/off" && path != "/api/power/lock" && (Restricted.active || path.startsWith("/api/kids/")) &&
                path != "/api/kids/start" && !pinOk(session.headers["x-aerial-pin"])
            ) { app.orchard.tv.system.DiagLog.i("手机请求: 闸门拦截 path=$path")
                // 闸门拦截也要把 POST body 读尽丢弃: keep-alive 下未读 body 残留到下一请求,
                // 会被当成新请求行首词, NanoHTTPD 把 FE-ERR 当 method 解析出 400 白屏。
                val gateLen = session.headers["content-length"]?.toLongOrNull() ?: 0L
                if (gateLen in 1..16384) readBody(session, gateLen.toInt())
                return json(state().put("saved", false).put("kidsLocked", true)) }
            when {
                // 页面绝对不能进浏览器缓存: 换版本后手机还在跑旧的那份 index.html, 导入判定的
                // 新旧逻辑就会混在一起, 明明修过的东西手机那头看不出变化。
                path == "/" -> newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", page()).apply {
                    addHeader("Cache-Control", "no-store, no-cache, must-revalidate")
                    addHeader("Pragma", "no-cache")
                }
                session.method == Method.POST && path == "/api/kids/unlock" -> {
                    val ok = pinOk(form(session)["pin"])
                    json(state().put("saved", ok).put("pinRight", ok))
                }
                session.method == Method.POST && path == "/api/kids/allow" -> {
                    val minutes = form(session)["minutes"]?.toIntOrNull()
                    onMain { Restricted.allow(minutes?.takeIf { it > 0 }); KidsWatch.poke() }
                    json(state().put("saved", true))
                }
                session.method == Method.POST && path == "/api/kids/config" -> kidsConfig(form(session))
                session.method == Method.POST && path == "/api/kids/leave" -> {
                    onMain { Restricted.suspend(); KidsWatch.poke(); app.orchard.tv.HomeViewModel.notifyRestrictedChanged() }
                    json(state().put("saved", true))
                }
                session.method == Method.POST && path == "/api/kids/start" -> {
                    val can = Restricted.enabled && Restricted.allowed.isNotEmpty()
                    if (can) onMain { Restricted.start(); KidsWatch.poke(); app.orchard.tv.HomeViewModel.notifyRestrictedChanged() }
                    json(state().put("saved", can))
                }
                path == "/api/state" -> runCatching { json(state()) }.getOrElse { e ->
                    app.orchard.tv.system.DiagLog.e("state 序列化失败", e); json(org.json.JSONObject())
                }
                // 仅回传遥控器当前停留的焦点卡键, 供前端高频轻量轮询跟随焦点描边, 不必等 2s 全量 state 整表重建。
                path == "/api/focus-keys" -> json(JSONObject()
                    .put("focusAppKey", HomeViewModel.instance?.focusedAppKey ?: "")
                    .put("focusLiveId", HomeViewModel.instance?.focusedLiveId ?: "")
                    .put("pendingLiveId", HomeViewModel.instance?.pendingLiveSourceId ?: "")
                    .put("readyLiveId", if (HomeViewModel.instance?.liveActuallyPlaying == true) HomeViewModel.instance?.currentLiveSourceId ?: "" else "")
                    .put("liveLoading", HomeViewModel.instance?.liveLoading == true)
                )
                // 手机端「更多」: 默认把内容回到页面里显示, 带 download=1 才作为附件下载。
                // 这两种是同一份文本, 区别只在响应头 —— 页面里看和存到手机上下载目录各走一条。
                path == "/api/diagnostics" -> textFile(Diagnostics.report(context), "aerial-diag",
                    download = queryOf(session.queryParameterString, "download") != null)
                path == "/api/log" -> logStream(app.orchard.tv.system.DiagLog.exportSource(), "aerial-log",
                    download = queryOf(session.queryParameterString, "download") != null)
                // 手机页把壳桥存在性/壳版本/壳侧状态栏打点时序回传落后端快照, 供 diagnostics 报告附带。
                session.method == Method.POST && path == "/api/diag-hook" -> {
                    val len = session.headers["content-length"]?.toLongOrNull() ?: 0L
                    val body = if (len in 1..16384) readBody(session, len.toInt()) else ""
                    if (body.isNotEmpty()) {
                        // pv= 开头是手机页启动回传的自身版本号; FE-ERR 是逐条打点进环形缓冲; 其余是整段自检快照。
                        if (body.startsWith("pv=")) app.orchard.tv.system.DiagLog.i("手机页版本: $body")
                        else if (body.startsWith("FE-ERR ")) app.orchard.tv.system.Diagnostics.appendHookLine(body)
                        else app.orchard.tv.system.Diagnostics.hookSnapshot = body
                    }
                    json(JSONObject().put("ok", true))
                }
                // 手机端「更多 → 备份」: 下载整机备份(zip), 或上传一个备份包覆盖本机
                // 打包和下载拆成两步: 浏览器要等到响应头才会弹下载框, 若在同一步里边打边等,
                // 用户看到的就是「点了没反应」。先打包(页面显示进度), 打完再让他去取现成的包。
                path == "/api/backup/prepare" -> {
                    // fresh=1 表示"我要最新的一份", 不fresh 就用缓存里十分钟内打好的。
                    val fresh = session.parms["fresh"] ?: queryOf(session.queryParameterString, "fresh")
                    backupPrepare(fresh == "1")
                }
                path == "/api/backup/state" -> backupState()
                path == "/api/backup" -> backupDownload()
                session.method == Method.POST && path == "/api/restore" -> restoreBackup(session)
                // 恢复后进程自杀重启, 手机可能没收到那条回复: 按同一个 id 回查结果。
                path == "/api/restore-result" -> {
                    // 有的 NanoHTTPD 版本不把 GET 参数塞进 parms, 两种都试。
                    val id = session.parms["id"] ?: queryOf(session.queryParameterString, "id")
                    val found = app.orchard.tv.system.Backup.restoreState(context, id)
                    // 手机每次回查都留一笔: 到底是没回查、还是回查了却对不上 id, 一看就知道。
                    app.orchard.tv.system.Backup.trace(
                        context,
                        "回查: id=${id.ifEmpty { "-" }} -> ${found?.optString("state") ?: "not-found"}",
                    )
                    json(found ?: JSONObject().put("state", "unknown"))
                }
                // 手机端把它这一侧看到的每一步(上传状态、每轮回查结果)送回来, 落在 trace 里。
                // 服务端的成败和手机端的提示对不上时, 这段就是唯一能对齐两边的东西。
                session.method == Method.POST && path == "/api/restore-log" -> {
                    val len = session.headers["content-length"]?.toLongOrNull() ?: 0L
                    val body = if (len in 1..8192) readBody(session, len.toInt()) else ""
                    if (body.isNotEmpty()) app.orchard.tv.system.Backup.trace(context, "手机端导入过程:\n$body")
                    json(JSONObject().put("ok", true))
                }
                path.startsWith("/thumb/") -> thumb(path.removePrefix("/thumb/").substringBefore('?'), session.parameters)
                path.startsWith("/video/") -> videoFile(session, java.net.URLDecoder.decode(path.removePrefix("/video/").substringBefore('?'), "UTF-8"))
                session.method == Method.POST && path.startsWith("/live-icon/") -> {
                    val id = path.removePrefix("/live-icon/").substringBefore('?')
                    val files = HashMap<String, String>()
                    session.parseBody(files)
                    val tmpPath = files["file"]
                    if (tmpPath != null) {
                        val src = java.io.File(tmpPath)
                        // 缩放保存
                        val bmp = android.graphics.BitmapFactory.decodeFile(src.absolutePath)
                        if (bmp != null) {
                            val scaled = if (bmp.width > 480) android.graphics.Bitmap.createScaledBitmap(bmp, 480, (480 * bmp.height / bmp.width), true) else bmp
                            val out = java.io.File(context.filesDir, "live_icon_$id.jpg")
                            val fos = java.io.FileOutputStream(out)
                            scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, fos)
                            fos.close()
                            app.orchard.tv.apps.LiveAvatar.invalidateBlur(context, id)
                        }
                    }
                    onMain {
                        // 上传成功后切到「我的图片」模式, 否则内置/头像模式会把新上传图盖掉。
                        app.orchard.tv.apps.LiveAvatar.setIconMode(context, id, app.orchard.tv.apps.LiveAvatar.MODE_OWN)
                        app.orchard.tv.HomeViewModel.notifyLiveSourcesChanged()
                    }
                    json(state())
                }
                path.startsWith("/live-icon/") -> liveIcon(path.removePrefix("/live-icon/"), session)
                path.startsWith("/live-frame/") -> liveFrame(path.removePrefix("/live-frame/"))
                session.method == Method.POST && path == "/api/wallpaper" -> {
                    val id = form(session)["id"].orEmpty()
                    onMain { Wallpapers.select(id) }
                    json(state())
                }
                // 手机端的检查更新: 和电视面板是同一套东西(Updates), 手机上只显示状态、按按钮;
                // 下载与安装仍在电视那头走包安装会话, 手机只轮询进度。
                path == "/api/update" && session.method == Method.GET -> json(updateState())
                session.method == Method.POST && path == "/api/update/check" -> {
                    onMain { Updates.checkIfStale(force = true) }
                    json(updateState())
                }
                session.method == Method.POST && path == "/api/update/install" -> {
                    onMain { Updates.install(context) }
                    json(updateState())
                }
                // Turn the TV off from the phone (issue #1615): standby through the guard, as the
                // power key; where the guard cannot, the page does not offer it ("canSleep").
                session.method == Method.POST && path == "/api/power/off" -> {
                    json(state().put("saved", HomeGuardService.sleep("phone page")))
                }
                // 家长操作: 电视锁定。锁定免密(家长已在手机端操作); 解除必须验家长密码, 未设密码时直接放行。
                session.method == Method.POST && path == "/api/power/lock" -> {
                    // 表单只解析一次: parseBody 重复调用会二次消费 body 流, 第二次 parameters 可能取不到值。
                    val t0 = SystemClock.elapsedRealtime()
                    val f = form(session)
                    val wantOn = f["locked"] == "1"
                    val typedPin = f["pin"]
                    DiagLog.i("电视锁定: 入参 locked=${f["locked"]} pin空=${typedPin.isNullOrEmpty()} len=${typedPin?.length ?: 0} 键=[${f.keys.joinToString(",")}] wantOn=$wantOn pinSet=${AerialSettings.pinSet}")
                    if (wantOn) {
                        onMain { TvLock.set(true) }
                        DiagLog.i("电视锁定: 耗时=${SystemClock.elapsedRealtime() - t0}ms")
                        json(state().put("saved", true).put("tvLocked", true))
                    } else {
                        val ok = !AerialSettings.pinSet || pinOk(typedPin)
                        DiagLog.i("电视锁定解除: pin空=${typedPin.isNullOrEmpty()} len=${typedPin?.length ?: 0} match=${AerialSettings.pinMatches(typedPin ?: "")} misses=$pinMisses rest=${SystemClock.elapsedRealtime() < pinRestUntil} ok=$ok 耗时=${SystemClock.elapsedRealtime() - t0}ms")
                        if (ok) onMain { TvLock.set(false) }
                        json(state().put("saved", ok).put("pinRight", ok).put("tvLocked", false))
                    }
                }
                session.method == Method.POST && path == "/api/screensaver" -> {
                    val mode = ScreensaverMode.of(form(session)["mode"])
                    onMain { Wallpapers.chooseScreensaver(mode) }
                    json(state())
                }
                // B 站账号: 手机上扫码登录, 与电视面板共用 BiliLogin / BiliAccount。
                path == "/api/bili" && session.method == Method.GET -> {
                    // 页面版本握手: 手机那头可能还开着上一版 index.html, 那份旧代码不是电视能改的,
                    // 只能告诉它「本机已经换了版本」, 让它自己重载一次, 换成本机包里这一份。
                    val pv = queryOf(session.queryParameterString, "pv").toIntOrNull()
                    val ver = app.orchard.tv.BuildConfig.VERSION_CODE
                    if (pv != null && pv != ver && pv != lastPageVersion) {
                        lastPageVersion = pv
                        app.orchard.tv.system.DiagLog.i("手机页版本 $pv 与本机 $ver 不一致, 已请手机页重载")
                    }
                    val logged = BiliAccount.loggedIn
                    // 退登后扫码相位可能残留 ok: 仅把这一残留成功态归一 idle; 扫码中(qr/wait/confirm/
                    // expired/failed)是未登录流程, 原样下发, 否则手机页永远拿不到二维码显不出来。
                    val rawPhase = BiliPhone.phase
                    val phase = if (!logged && rawPhase == "ok") "idle" else rawPhase
                    json(JSONObject()
                        .put("loggedIn", logged)
                        .put("uid", BiliAccount.uid ?: "")
                        .put("phase", phase)
                        .put("hasQr", BiliPhone.qrUrl != null)
                        .put("ver", ver)
                        // 二维码链接随扫码流程下发(未登录态也带), 手机页「打开登录页」直接挂 <a href>。
                        .put("url", BiliPhone.qrUrl ?: ""))
                }
                // 手机页点了「打开 B 站登录页」: 只记一条日志, 用来分清「点没点到新页面」和「外壳有没有真跳」。
                session.method == Method.POST && path == "/api/bili/open" -> {
                    val f = form(session)
                    app.orchard.tv.system.DiagLog.i(
                        "手机页点了打开登录页: 页面版本 ${f["pv"] ?: "未知"}, 地址 ${(f["url"] ?: "").take(120).ifEmpty { "(空)" }}"
                    )
                    json(JSONObject().put("ok", true))
                }
                session.method == Method.POST && path == "/api/bili" -> {
                    when (form(session)["action"]) {
                        "logout" -> {
                            BiliAccount.clear()
                            BiliPhone.reset()
                            json(JSONObject().put("ok", true).put("loggedIn", false))
                        }
                        else -> {
                            BiliPhone.start()
                            json(JSONObject().put("ok", true).put("phase", BiliPhone.phase))
                        }
                    }
                }
                path == "/api/bili/qr" -> biliQr()
                // 手机端「打开 B 站登录页」: 只回那条登录链接, 由手机自己决定用浏览器还是 App 打开。
                path == "/api/bili/qr-url" -> json(JSONObject().put("url", BiliPhone.qrUrl ?: ""))
                // H5 直连弹幕 ws 前取凭据: token + wss 主机列表(连接在 H5 侧建立)。
                // room 可直传数字房间号; 也可传 url(完整地址/短链), 后端跟随跳转解析。
                session.method == Method.GET && path == "/api/bili/danmu-info" -> {
                    val rawUrl = queryOf(session.queryParameterString, "url")
                    val room = queryOf(session.queryParameterString, "room")?.toLongOrNull()
                        ?: DanmakuApi.resolveRoomId(rawUrl)
                    app.orchard.tv.system.DiagLog.i("弹幕配置请求: room=$room url=${rawUrl.orEmpty().take(80)}")
                    val info = room?.let { DanmakuApi.danmuInfo(it) }
                    if (info == null) json(JSONObject().put("ok", false))
                    else {
                        val hosts = JSONArray()
                        info.hosts.forEach { hosts.put(JSONObject().put("host", it.host).put("wssPort", it.wssPort)) }
                        json(JSONObject().put("ok", true).put("room", room).put("token", info.token).put("uid", BiliAccount.uid ?: "").put("buvid", BiliLiveApi.buvid3()).put("hosts", hosts))
                    }
                }
                // 表情列表走原生代理: 复用登录 cookie, H5 不接触登录态。
                session.method == Method.GET && path == "/api/bili/emoticons" -> {
                    val rawUrl = queryOf(session.queryParameterString, "url")
                    val room = queryOf(session.queryParameterString, "room")?.toLongOrNull()
                        ?: DanmakuApi.resolveRoomId(rawUrl)
                    val list = room?.let { DanmakuApi.emoticons(it) }.orEmpty()
                    val arr = JSONArray()
                    list.forEach { e ->
                        arr.put(JSONObject()
                            .put("url", e.url).put("width", e.width).put("height", e.height)
                            .put("unique", e.unique).put("label", e.label)
                            .put("category", e.category).put("pkgName", e.pkgName))
                    }
                    json(JSONObject().put("ok", true).put("emotes", arr))
                }
                // 表情图走原生代理: WebView 的 img 会自动带本地页 Referer(localhost), B 站图床对该 Referer 回 403,
                // 直链裂图; 原生侧不带被拦的 Referer 拉字节后裸回, H5 本地代理地址不再触发图床防盗链。
                session.method == Method.GET && path == "/api/bili/emote-img" -> {
                    emoteImageResponse(queryOf(session.queryParameterString, "url"))
                        ?: text(Response.Status.NOT_FOUND, "")
                }
                // 发弹幕走原生代理: cookie/csrf 只在原生侧, H5 不接触登录态。
                session.method == Method.POST && path == "/api/bili/danmu-send" -> {
                    val f = form(session)
                    val room = f["roomid"]?.toLongOrNull()
                        ?: DanmakuApi.resolveRoomId(f["url"])
                    val msg = f["msg"].orEmpty()
                    val dmType = f["dm_type"]?.toIntOrNull() ?: 0
                    if (room == null) json(JSONObject().put("ok", false).put("reason", "no-room"))
                    else when (val r = DanmakuApi.send(room, msg, dmType = dmType)) {
                        is SendResult.Success -> json(JSONObject().put("ok", true))
                        is SendResult.NotLoggedIn -> json(JSONObject().put("ok", false).put("reason", "login"))
                        is SendResult.Failure -> json(JSONObject().put("ok", false).put("reason", r.message).put("code", r.code))
                    }
                }
                session.method == Method.POST && path == "/api/setting" -> {
                    // The few on/off settings the phone page shows, as Personalize does.
                    val f = form(session)
                    val on = f["on"] == "1"
                    val known = when (f["key"]) {
                        "wallpaperAlwaysMoves" -> { onMain { AerialSettings.chooseWallpaperAlwaysMoves(on) }; true }
                        "showWeather" -> { onMain { AerialSettings.chooseShowWeather(on) }; true }
                        "screensaverClock" -> { onMain { AerialSettings.chooseScreensaverClock(on) }; true }
                        "screensaverCaption" -> { onMain { AerialSettings.chooseScreensaverCaption(on) }; true }
                        "photoMinutes" -> {
                            val m = f["value"]?.toIntOrNull()
                            if (m == null || m !in 1..AerialSettings.DAY_MINUTES) false
                            else { onMain { AerialSettings.choosePhotoMinutes(m); Wallpapers.rotateIfDue() }; true }
                        }
                        "danmakuOn" -> { onMain { AerialSettings.chooseDanmakuOn(on) }; true }
                        "autoImmersiveOn" -> { onMain { AerialSettings.chooseAutoImmersiveOn(on) }; true }
                        "wallpaperSoundOn" -> { onMain { AerialSettings.chooseWallpaperSound(on) }; true }
                        "danmakuBlockTop" -> { onMain { AerialSettings.chooseDanmakuBlockTop(on) }; true }
                        "danmakuBlockBottom" -> { onMain { AerialSettings.chooseDanmakuBlockBottom(on) }; true }
                        "danmakuBlockColor" -> { onMain { AerialSettings.chooseDanmakuBlockColor(on) }; true }
                        "danmakuSpeed", "danmakuOpacity", "danmakuFont", "danmakuArea" -> {
                            val v = f["value"]?.toIntOrNull()
                            if (v == null) false
                            else {
                                onMain {
                                    when (f["key"]) {
                                        "danmakuSpeed" -> AerialSettings.chooseDanmakuSpeed(v)
                                        "danmakuOpacity" -> AerialSettings.chooseDanmakuOpacity(v)
                                        "danmakuFont" -> AerialSettings.chooseDanmakuFont(v)
                                        "danmakuArea" -> AerialSettings.chooseDanmakuArea(v)
                                    }
                                }
                                true
                            }
                        }
                        "danmakuBlockWords" -> {
                            val words = f["value"].orEmpty().split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
                            onMain { AerialSettings.chooseDanmakuBlockWords(words) }
                            true
                        }
                        "liveTab" -> {
                            val v = f["value"].orEmpty()
                            if (v != "custom" && v != "follow" && v != "tv") false
                            else { onMain { AerialSettings.chooseLiveTab(v) }; true }
                        }
                        else -> false
                    }
                    json(state().put("saved", known))
                }
                // 手机页「壁纸与屏保」那一格最下面的屏保四项: 类型、航拍画质、开始时间、返回键。
                session.method == Method.GET && path == "/api/saver" -> {
                    val lang = queryOf(session.queryParameterString, "lang") ?: "zh"
                    json(SaverPanel.schema(context, lang))
                }
                session.method == Method.POST && path == "/api/saver" -> {
                    val f = form(session)
                    val key = f["key"].orEmpty()
                    val value = f["value"].orEmpty()
                    var ok = false
                    try {
                        onMain { ok = SaverPanel.set(context, key, value) }
                    } catch (e: Exception) {
                        app.orchard.tv.system.DiagLog.e("手机页屏保设置失败: $key=$value", e)
                    }
                    app.orchard.tv.system.DiagLog.i("手机页屏保: $key=$value -> saved=$ok")
                    json(state().put("saved", ok))
                }
                // 电视个性化面板里那些设置: 手机页照电视的 strings.xml 拿文案, 按电视同一套
                // choose* 写进去。壁纸/屏保/隐藏卡片不在这里, 手机页别的标签页已有。
                session.method == Method.GET && path == "/api/prefs" -> {
                    val lang = queryOf(session.queryParameterString, "lang") ?: "zh"
                    json(PhonePrefs.schema(context, lang))
                }
                session.method == Method.POST && path == "/api/prefs" -> {
                    val f = form(session)
                    var ok = false
                    onMain { ok = PhonePrefs.set(f["key"].orEmpty(), f["value"].orEmpty()) }
                    val pk = f["key"].orEmpty()
                    if (pk.startsWith("kids")) app.orchard.tv.system.DiagLog.i("手机页守护: $pk=${f["value"].orEmpty()} -> saved=$ok")
                    json(JSONObject().put("ok", ok))
                }
                session.method == Method.POST && path == "/api/focus" -> {
                    val style = FocusStyle.of(form(session)["style"])
                    onMain { AerialSettings.chooseFocusStyle(style) }
                    json(state())
                }
                session.method == Method.POST && path == "/api/live/leave" -> {
                    // 手机端「离开直播」: 电视端焦点从直播预览卡迁到相邻普通应用卡。
                    onMain { HomeViewModel.instance?.requestLeaveLiveFocus() }
                    json(state())
                }
                session.method == Method.POST && path == "/api/delete" -> {
                    val id = form(session)["id"].orEmpty()
                    onMain { Wallpapers.deletePhoto(id) }
                    json(state())
                }
                session.method == Method.POST && path == "/api/upload" -> upload(session)
                session.method == Method.POST && path == "/api/videos/send" -> video(session)
                session.method == Method.POST && path == "/api/videos/delete" -> {
                    val removed = ScreensaverVideos.delete(context, form(session)["id"].orEmpty())
                    if (removed) onMain { Wallpapers.videosChanged() }
                    json(state().put("removed", removed))
                }
                session.method == Method.POST && path == "/api/wallpaper/rename" -> {
                    val f = form(session)
                    val id = f["id"].orEmpty(); val name = f["name"].orEmpty()
                    val saved = when {
                        id.startsWith(Wallpapers.VIDEO_PREFIX) -> {
                            val done = ScreensaverVideos.rename(context, id.removePrefix(Wallpapers.VIDEO_PREFIX), name)
                            if (done) onMain { Wallpapers.videosChanged() }
                            done
                        }
                        id.startsWith("photo:") -> { onMain { Wallpapers.renamePhoto(id, name) }; true }
                        else -> false
                    }
                    json(state().put("saved", saved))
                }
                session.method == Method.POST && path == "/api/wallpaper/collection" -> {
                    val f = form(session)
                    val id = f["id"].orEmpty()
                    val members = f["members"]?.split('\n')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
                    val kind = when (id) {
                        Wallpapers.VIDEOS -> WallpaperKind.Video
                        Wallpapers.ROTATE_PHOTOS -> WallpaperKind.Photo
                        else -> null
                    }
                    var saved = false
                    if (kind != null) onMain { saved = Wallpapers.setCollection(kind, members) }
                    json(state().put("saved", saved))
                }
                path.startsWith("/tile/") -> tile(java.net.URLDecoder.decode(path.removePrefix("/tile/"), "UTF-8"), own = session.parameters["art"]?.firstOrNull() == "own", previewCustom = session.parameters["custom"]?.firstOrNull() == "1")
                // 儿童与长辈窗口里的卡片封面: 候选表里有直播卡片, 不在 loaded/pinned 里, /tile/ 找不到它们。
                path.startsWith("/kids/art/") -> kidsArt(java.net.URLDecoder.decode(path.removePrefix("/kids/art/"), "UTF-8"))
                path.startsWith("/library/") -> libraryPicture(java.net.URLDecoder.decode(path.removePrefix("/library/"), "UTF-8"), session.parameters["c"]?.firstOrNull())
                session.method == Method.POST && path == "/api/icon" -> icon(session)
                session.method == Method.POST && path == "/api/source/name" -> {
                    val f = form(session)
                    val source = AppCatalog.pinnedSources.firstOrNull { it.key == f["app"] }?.source
                    // On the main thread before answering, so the state sent back has the new name.
                    if (source != null) runBlocking(Dispatchers.Main) { SourceLooks.rename(source.id, f["name"]) }
                    json(state())
                }
                session.method == Method.POST && path == "/api/app/name" -> {
                    val f = form(session)
                    val key = f["app"].orEmpty()
                    val source = AppCatalog.pinnedSources.firstOrNull { it.key == key }?.source
                    // On the main thread before answering, so the state sent back has the new name.
                    val saved = when {
                        source != null -> { runBlocking(Dispatchers.Main) { SourceLooks.rename(source.id, f["name"]) }; true }
                        AppCatalog.loaded.any { it.key == key } -> { runBlocking(Dispatchers.Main) { AppNames.rename(key, f["name"]) }; true }
                        else -> false
                    }
                    json(state().put("saved", saved))
                }
                session.method == Method.POST && path == "/api/layout" -> layout(form(session))
                session.method == Method.POST && path == "/api/source/device" -> {
                    val f = form(session)
                    val source = AppCatalog.pinnedSources.firstOrNull { it.key == f["app"] }?.source
                    // As from the tile's menu: a device names the tile after it, "" goes back to the plain input.
                    if (source != null) runBlocking(Dispatchers.Main) { SourceLooks.chooseDevice(source.id, SourceDevice.of(f["device"])) }
                    json(state().put("saved", source != null))
                }
                session.method == Method.POST && path == "/api/app/boot-target" -> {
                    val f = form(session)
                    val key = f["app"].orEmpty()
                    val entry = AppCatalog.home.firstOrNull { it.key == key }
                        ?: AppCatalog.loaded.firstOrNull { it.key == key }
                    // 再点当前目标即取消; 信号源与 App 互斥, 写回同一套 choose 方法。
                    runBlocking(Dispatchers.Main) {
                        when {
                            entry?.source != null -> {
                                val next = if (AerialSettings.bootSource == entry.source!!.id) null else entry.source!!.id
                                AerialSettings.chooseBootSource(next)
                            }
                            entry != null -> {
                                val next = if (AerialSettings.bootApp == key) null else key
                                AerialSettings.chooseBootApp(next)
                            }
                        }
                    }
                    json(state())
                }
                session.method == Method.POST && path == "/api/app/open" -> {
                    val f = form(session)
                    val key = f["app"].orEmpty()
                    val entry = AppCatalog.home.firstOrNull { it.key == key }
                        ?: AppCatalog.loaded.firstOrNull { it.key == key }
                    // 立即打开: 直接在电视端拉起该应用; 仅普通已安装应用, 信号源/文件夹/快捷方式不参与。
                    if (entry != null && entry.source == null && entry.folder == null && entry.shortcut == null) {
                        runBlocking(Dispatchers.Main) { runCatching { context.startActivity(entry.launchIntent()) } }
                    }
                    json(state())
                }
                session.method == Method.POST && path == "/api/app/live-app" -> {
                    val f = form(session)
                    val key = f["app"].orEmpty()
                    val entry = AppCatalog.home.firstOrNull { it.key == key }
                        ?: AppCatalog.loaded.firstOrNull { it.key == key }
                    // 仅普通已安装应用可加入/移出直播预览; 信号源/文件夹/快捷方式不参与。
                    if (entry != null && entry.source == null && entry.folder == null && entry.shortcut == null) {
                        runBlocking(Dispatchers.Main) { AerialSettings.toggleLiveApp(key) }
                    }
                    json(state())
                }
                session.method == Method.POST && path == "/api/source/pin" -> {
                    val f = form(session)
                    val id = f["id"].orEmpty()
                    val pin = AppCatalog.pinSource
                    val known = AppCatalog.sources.any { it.id == id }
                    if (known && pin != null) runBlocking(Dispatchers.Main) { pin(id, f["pinned"] == "1") }
                    json(state().put("saved", known && pin != null))
                }
                session.method == Method.POST && path == "/api/folder/name" -> {
                    val f = form(session)
                    val id = f["id"].orEmpty()
                    val name = f["name"].orEmpty().trim().take(FOLDER_NAME_MAX)
                    val rename = AppCatalog.renameFolder
                    val known = AppCatalog.folders.any { it.folder?.id == id }
                    // On the main thread before answering, so the state sent back has the new name.
                    if (known && name.isNotEmpty() && rename != null) runBlocking(Dispatchers.Main) { rename(id, name) }
                    json(state().put("saved", known && name.isNotEmpty() && rename != null))
                }
                path == "/api/library/all" -> json(libraryCatalog())
                session.method == Method.POST && path == "/api/icon/pick" -> {
                    // One of the library's pictures or the app's own art for one app; either
                    // replaces a picture sent from the phone.
                    val f = form(session)
                    val pkg = f["app"].orEmpty()
                    val customPick = f["pick"] == "custom"
                    val pick = when (f["pick"]) {
                        "library" -> IconLibrary.Pick.Library
                        "own" -> IconLibrary.Pick.Own
                        else -> null
                    }
                    val choice = f["choice"]?.takeIf { it.isNotEmpty() }
                    // Another app's picture, picked from the whole library (issue #1486).
                    val from = f["from"]?.takeIf { it.isNotEmpty() && it != pkg }
                    val ok = installed(pkg) && when {
                        customPick -> CustomIcons.saved(pkg)
                        pick == null -> false
                        pick != IconLibrary.Pick.Library -> true
                        from != null -> choice != null && IconLibrary.catalog()[from].orEmpty().any { it.id == choice }
                        else -> IconLibrary.choices(pkg).any { choice == null || it.id == choice }
                    }
                    // A borrowed picture is fetched before the pick is kept, so a failed download
                    // leaves the tile as it was rather than on a picture that is not there.
                    if (ok && from != null) {
                        val picture = IconLibrary.catalog()[from].orEmpty().first { it.id == choice }
                        if (!IconLibrary.fetch(picture)) return@runCatching json(state().put("saved", false))
                    }
                    if (ok) {
                        when {
                            // 切回上传图: 只重新启用, 文件一直在候选里。
                            customPick -> CustomIcons.enable(pkg)
                            // 选自带/精选图: 停用上传图但保留文件, 候选仍在, 可再切回。
                            else -> {
                                CustomIcons.disable(pkg)
                                // Kept even for the library, which most apps use anyway: a firmware app
                                // drawn as Aerial's own tile takes it only when picked.
                                IconLibrary.choose(pkg, pick, choice, from)
                            }
                        }
                        runBlocking(Dispatchers.Main) { CustomIcons.changed(); IconLibrary.changed() }
                    }
                    json(state().put("saved", ok))
                }
                session.method == Method.POST && path == "/api/icon/reset" -> {
                    val pkg = form(session)["app"].orEmpty()
                    if (installed(pkg)) { CustomIcons.clear(pkg); onMain { CustomIcons.changed() } }
                    json(state())
                }
                session.method == Method.GET && path.startsWith("/vendor/") -> vendorAsset(path.removePrefix("/vendor/"))
                session.method == Method.GET && path == "/api/weather/regions" -> regions()
                session.method == Method.POST && path == "/api/weather/city" -> {
                    val f = form(session)
                    val prov = f["prov"].orEmpty(); val city = f["city"].orEmpty(); val county = f["name"].orEmpty()
                    val found = county.isNotBlank() && runBlocking(Dispatchers.Main) { Weather.choose(prov, city, county) }
                    json(state().put("found", found))
                }
                session.method == Method.POST && path == "/api/weather/auto" -> {
                    runBlocking(Dispatchers.Main) { Weather.useNetworkLocation() }
                    json(state())
                }
                session.method == Method.POST && path == "/api/weather/placename" -> {
                    val name = form(session)["name"].orEmpty()
                    runBlocking(Dispatchers.Main) { Weather.setCustomPlaceName(name) }
                    json(state())
                }
                session.method == Method.POST && path == "/api/weather/location" -> {
                    val f = form(session)
                    val lat = f["lat"]?.toDoubleOrNull()
                    val lon = f["lon"]?.toDoubleOrNull()
                    val found = lat != null && lon != null && runBlocking(Dispatchers.Main) { Weather.chooseByLocation(lat, lon) }
                    json(state().put("found", found))
                }
                session.method == Method.POST && path == "/api/live-source" -> {
                    val f = form(session)
                    val prefs = context.getSharedPreferences("live_sources", Context.MODE_PRIVATE)
                    val id = f["id"].orEmpty()
                    var savedId = id
                    var oldUrl = ""
                    if (id.isNotEmpty()) {
                        if (id.startsWith("preset_")) {
                            // 预设源: 存name/url覆盖; 名称留空即清除覆盖, 回到预设本名。
                            val overrides = org.json.JSONObject(prefs.getString("overrides", "{}") ?: "{}")
                            val o = overrides.optJSONObject(id) ?: org.json.JSONObject()
                            oldUrl = o.optString("url", "")
                            val vname = f["name"]?.trim().orEmpty()
                            if (vname.isNotBlank()) { o.put("name", vname); o.put("custom", vname) }
                            else { o.remove("name"); o.remove("custom") }
                            f["url"]?.let { o.put("url", it.trim()) }
                            overrides.put(id, o)
                            prefs.edit().putString("overrides", overrides.toString()).apply()
                        } else {
                            val list = org.json.JSONArray(prefs.getString("custom_list", "[]") ?: "[]")
                            for (i in 0 until list.length()) {
                                if (list.getJSONObject(i).optString("id") == id) {
                                    val o = list.getJSONObject(i)
                                    oldUrl = o.optString("url", "")
                                    val vname = f["name"]?.trim().orEmpty()
                                    val anchor = app.orchard.tv.apps.LiveAvatar.cachedName(context, id) ?: ""
                                    val keep = o.optString("name", "")
                                    if (vname.isNotBlank()) {
                                        o.put("name", vname); o.put("custom", vname)
                                    } else {
                                        // 留空: 清除覆盖名; 生效名回退主播昵称/原名, 供卡片展示。
                                        o.put("custom", ""); o.put("name", anchor.ifBlank { keep })
                                    }
                                    f["url"]?.let { o.put("url", it.trim()) }
                                    break
                                }
                            }
                            prefs.edit().putString("custom_list", list.toString()).apply()
                        }
                    } else {
                        val list = org.json.JSONArray(prefs.getString("custom_list", "[]") ?: "[]")
                        savedId = "custom_" + System.currentTimeMillis()
                        list.put(org.json.JSONObject()
                            .put("id", savedId)
                            .put("name", f["name"].orEmpty().ifBlank { app.orchard.tv.apps.LiveAvatar.cachedName(context, savedId) ?: "直播" })
                            .put("custom", f["name"].orEmpty().trim().ifBlank { "" })
                            .put("url", f["url"].orEmpty().trim())
                            .put("isBilibili", f["url"].orEmpty().contains("b23.tv") || f["url"].orEmpty().contains("live.bilibili.com"))
                            .put("colorIndex", list.length()))
                        prefs.edit().putString("custom_list", list.toString()).apply()
                    }
                    onMain { app.orchard.tv.HomeViewModel.notifyLiveSourcesChanged() }
                    // 刚保存/改了地址: 不等 30s 状态轮询, 即时异步拉一次主播头像, 落盘后刷新卡片图标。
                    val savedUrl = f["url"].orEmpty().trim()
                    if (savedId.isNotEmpty() && savedUrl.isNotEmpty()) {
                        // 地址换了: 先清上一路主播头像与帧快照缓存, 再即时拉新房主头像。
                        if (savedUrl != oldUrl) {
                            app.orchard.tv.apps.LiveAvatar.invalidateAvatar(context, savedId)
                            app.orchard.tv.apps.LiveAvatar.invalidateFrame(context, savedId)
                        }
                        app.orchard.tv.HomeViewModel.fetchAvatarNow(savedId, savedUrl)
                    }
                    json(state())
                }
                session.method == Method.POST && path == "/api/live-source/delete" -> {
                    val id = form(session)["id"].orEmpty()
                    val prefs = context.getSharedPreferences("live_sources", Context.MODE_PRIVATE)
                    if (id.startsWith("preset_")) {
                        // 预设源删除=隐藏
                        val hidden = mutableSetOf<String>().apply {
                            addAll(prefs.getStringSet("hidden", emptySet()) ?: emptySet())
                        }
                        hidden.add(id)
                        prefs.edit().putStringSet("hidden", hidden).apply()
                    } else {
                        val list = org.json.JSONArray(prefs.getString("custom_list", "[]") ?: "[]")
                        val newList = org.json.JSONArray()
                        for (i in 0 until list.length()) {
                            val o = list.getJSONObject(i)
                            if (o.optString("id") != id) newList.put(o)
                        }
                        prefs.edit().putString("custom_list", newList.toString()).apply()
                    }
                    app.orchard.tv.apps.LiveAvatar.invalidateAvatar(context, id)
                    app.orchard.tv.apps.LiveAvatar.invalidateFrame(context, id)
                    app.orchard.tv.apps.LiveAvatar.invalidateIcon(context, id)
                    onMain {
                        val verb = if (id.startsWith("preset_")) "隐藏" else "删除"
                        app.orchard.tv.HomeViewModel.instance?.onLiveSourceDeleted(id, verb)
                        app.orchard.tv.HomeViewModel.notifyLiveSourcesChanged()
                    }
                    json(state())
                }
                session.method == Method.POST && path == "/api/live-source/hide" -> {
                    val f = form(session)
                    val id = f["id"].orEmpty()
                    val hide = f["hide"] == "1"
                    val prefs = context.getSharedPreferences("live_sources", Context.MODE_PRIVATE)
                    val hidden = mutableSetOf<String>().apply {
                        addAll(prefs.getStringSet("hidden", emptySet()) ?: emptySet())
                    }
                    if (hide) hidden.add(id) else hidden.remove(id)
                    prefs.edit().putStringSet("hidden", hidden).apply()
                    onMain {
                        if (hide) app.orchard.tv.HomeViewModel.instance?.onLiveSourceDeleted(id, "隐藏")
                        app.orchard.tv.HomeViewModel.notifyLiveSourcesChanged()
                    }
                    json(state())
                }
                session.method == Method.POST && path == "/api/live-source/reorder" -> {
                    val order = form(session)["order"].orEmpty()
                    val prefs = context.getSharedPreferences("live_sources", Context.MODE_PRIVATE)
                    prefs.edit().putString("order", order).apply()
                    onMain { app.orchard.tv.HomeViewModel.notifyLiveSourcesChanged() }
                    json(state())
                }
                session.method == Method.POST && path == "/api/live-source/quality" -> {
                    // 未登录不允许改清晰度: 与电视端菜单同口径, 后端兜底拒绝, 前端绕过也改不了。
                    if (!BiliAccount.loggedIn) {
                        json(JSONObject().put("ok", false).put("reason", "login"))
                    } else {
                        val f = form(session)
                        val id = f["id"].orEmpty()
                        val qn = f["qn"]?.toIntOrNull() ?: -1
                        if (id.isNotEmpty()) {
                            onMain {
                                val vm = HomeViewModel.instance
                                AerialSettings.chooseLiveQn(id, qn)
                                // 仅当前正在观看的这一路才重新取流换清晰度; 未在看的卡片只存偏好, 不触发电视端重载(与电视端菜单同规则)。
                                if (vm != null && id == vm.currentLiveSourceId) {
                                    vm.reloadLiveQuality()
                                }
                            }
                        }
                        json(state())
                    }
                }
                session.method == Method.POST && path == "/api/live-source/watch" -> {
                    val id = form(session)["id"].orEmpty()
                    app.orchard.tv.system.DiagLog.i("手机观看请求: id=$id")
                    if (id.isNotEmpty()) {
                        // 与电视端点选同一套: 先挂起, 新流真正开播才提交选中态。
                        // 空闲/屏保态下先唤回主屏, 否则预览层不激活、挂起的流没人消费。
                        onMain { HomeViewModel.instance?.let { it.wakeFromIdle(); it.pickSourceById(id) } }
                    }
                    json(state())
                }
                session.method == Method.POST && path == "/api/live-source/icon" -> {
                    val f = form(session)
                    val id = f["id"].orEmpty()
                    val mode = f["mode"].orEmpty()
                    if (id.isNotEmpty()) {
                        onMain {
                            app.orchard.tv.apps.LiveAvatar.setIconMode(context, id, mode)
                            app.orchard.tv.HomeViewModel.notifyLiveSourcesChanged()
                        }
                    }
                    json(state())
                }
                else -> text(Response.Status.NOT_FOUND, "Not found")
            }
        }.getOrElse {
            app.orchard.tv.system.DiagLog.e("手机请求处理失败 path=$path", it)
            Log.w(TAG, "request failed", it)
            text(Response.Status.INTERNAL_ERROR, "error")
        }
    }

    private fun page(): String {
        // 早期热更曾把下发页写到私有目录, 该写入方早已移除; 残留旧文件会盖过同包内新页面,
        // 版本自检一直报 page=旧号, 新守卫/界面改动都跑不到。先清掉这份历史残留, 始终读内置 assets。
        runCatching { java.io.File(context.filesDir, "web/index.html").delete() }
        val raw = context.assets.open("web/index.html").bufferedReader().use { it.readText() }
        return raw.replace("{{DEVICE}}", Build.MODEL.replace("_", " "))
    }

    /** 省→市→县三级行政区划表, 供手机页天气位置做联动下拉; 离线内置, 不连第三方。 */
    private fun regions(): Response = newFixedLengthResponse(
        Response.Status.OK, "application/json; charset=utf-8",
        context.assets.open("web/pca.json").bufferedReader().use { it.readText() }
    )

    /** 网页第三方库(hls.js/flv.js 等)离线内置在 assets/web/vendor/; 白名单文件名, 拦路径穿越。 */
    private val vendorAllowed = setOf("hls.min.js", "flv.min.js")
    private fun vendorAsset(name: String): Response {
        val safe = name.substringBefore('?').substringBefore('#')
        if (safe !in vendorAllowed) return text(Response.Status.NOT_FOUND, "Not found")
        val body = context.assets.open("web/vendor/$safe").bufferedReader().use { it.readText() }
        return newFixedLengthResponse(Response.Status.OK, "application/javascript; charset=utf-8", body)
    }

    /** 手机页「关于 Aerial」那张卡要看的东西: 版本、有没有新版、检查中、下载到哪一步。 */
    private fun updateState(): JSONObject {
        val inst = Updates.install
        val phase = when (inst) {
            is Updates.Install.Downloading -> "download"
            Updates.Install.Waiting -> "waiting"
            Updates.Install.Opened -> "opened"
            Updates.Install.NeedsPermission -> "perm"
            Updates.Install.NeedsStoragePermission -> "storage"
            is Updates.Install.Failed -> "failed"
            else -> "idle"
        }
        val pct = ((inst as? Updates.Install.Downloading)?.fraction ?: 0f) * 100f
        return JSONObject()
            .put("current", Updates.current)
            .put("code", app.orchard.tv.BuildConfig.VERSION_CODE)
            .put("available", Updates.available ?: "")
            .put("checking", Updates.checking)
            .put("upToDate", Updates.upToDate)
            .put("failed", Updates.checkFailed)
            .put("freshAt", Updates.freshAt)
            .put("phase", phase)
            .put("percent", pct.toInt())
    }

    private fun state(): JSONObject {
        val list = JSONArray()
        val selected = Wallpapers.selectedId
        Wallpapers.items.forEach { w ->
            val size = if (w.kind == WallpaperKind.Video) Wallpapers.videoSizeBytes(w.id) else 0L
            list.put(JSONObject().put("id", w.id).put("kind", w.kind.name.lowercase()).put("title", w.title).put("caption", w.caption ?: "").put("stamp", Wallpapers.pictureStamp(w)).put("size", size))
        }
        return JSONObject()
            // 页面版本握手: 手机端可能还开着上一版 index.html, 高频状态轮询都带上本机版本号,
            // 旧页面比对不一致就自行 reload 拉取新包这份。
            .put("ver", app.orchard.tv.BuildConfig.VERSION_CODE)
            .put("selected", selected)
            .put("latestDaily", Wallpapers.LATEST_DAILY)
            .put("rotatePhotos", Wallpapers.ROTATE_PHOTOS)
            .put("screensaver", Wallpapers.screensaver.key)
            .put("canSleep", HomeGuardService.canSleep)
            // 电视锁定: 家长从手机端一键锁死桌面, TV 端无退出入口, 手机端验密解除。
            .put("tvLocked", TvLock.locked)
            .put("screensaverFollows", Wallpapers.screensaverFollows)
            // 视频附上规格与降档状态: 手机页在卡片上标出降到的画幅(6.67 起导入即按硬件降档)。
            .put("videos", JSONArray().apply {
                ScreensaverVideos.all(context).forEach { film ->
                    val info = ScreensaverVideos.info(context, film.id)
                    put(JSONObject().put("id", film.id).put("name", film.name)
                        .put("res", info?.optString("opt", "").orEmpty())
                        .put("from", info?.optString("opt_from", "").orEmpty())
                        .put("doing", FilmOptimizer.busy(film.id)))
                }
            })
            .put("videoOrder", JSONArray().apply { Wallpapers.orderedVideos().forEach { put(Wallpapers.VIDEO_PREFIX + it.id) } })
            .put("photoOrder", JSONArray().apply { Wallpapers.orderedPhotos().forEach { put(it.id) } })
            .put("videoRoom", ScreensaverVideos.room(context))
            .put("focusStyle", AerialSettings.focusStyle.key)
            .put("kids", kidsState())
            .put("wallpaperAlwaysMoves", AerialSettings.wallpaperAlwaysMoves)
            .put("showWeather", AerialSettings.showWeather)
            .put("screensaverClock", AerialSettings.screensaverClock)
            .put("screensaverCaption", AerialSettings.screensaverCaption)
            // 轮流播放照片的换图间隔: 电视面板上那几档, 手机页照同一份列。
            .put("photoMinutes", AerialSettings.photoMinutes)
            .put("photoChoices", JSONArray().apply { AerialSettings.PHOTO_MINUTES.forEach { put(it) } })
            // 弹幕偏好: 两端共用同一份, H5 读取后按此渲染。
            .put("danmakuOn", AerialSettings.danmakuOn)
            .put("danmakuSpeed", AerialSettings.danmakuSpeed)
            .put("danmakuOpacity", AerialSettings.danmakuOpacity)
            .put("danmakuFont", AerialSettings.danmakuFont)
            .put("danmakuArea", AerialSettings.danmakuArea)
            .put("danmakuBlockTop", AerialSettings.danmakuBlockTop)
            .put("danmakuBlockBottom", AerialSettings.danmakuBlockBottom)
            .put("danmakuBlockColor", AerialSettings.danmakuBlockColor)
            .put("danmakuBlockWords", JSONArray().apply { AerialSettings.danmakuBlockWords.forEach { put(it) } })
            .put("autoImmersiveOn", AerialSettings.autoImmersiveOn)
            .put("wallpaperSoundOn", AerialSettings.wallpaperSoundOn)
            .put("wallpapers", list)
            .put("apps", JSONArray().apply {
                // Pinned inputs first, then apps by the name Home shows. [default] is the name a
                // blank one goes back to; [name] is the one typed on this page, if any.
                val apps = AppCatalog.loaded.map { it to (AppNames.of(it.key) ?: it.label) }.sortedBy { it.second }
                AppCatalog.pinnedSources.forEach { a ->
                    val src = a.source ?: return@forEach
                    // An input's label as Home will show it once it has arranged the new look.
                    val look = SourceLooks.of(src.id)
                    val label = look?.let { it.name ?: it.device?.let { d -> context.getString(d.label) } } ?: src.label
                    // The stamp makes the phone fetch the tile again once its picture changes.
                    put(JSONObject().put("key", a.key).put("label", label).put("default", src.label).put("custom", CustomIcons.saved(a.key)).put("stamp", CustomIcons.stamp(a.key))
                        .put("source", true).put("port", src.label).put("name", look?.name ?: "").put("device", look?.device?.key ?: "").put("look", look.hashCode()))
                }
                apps.forEach { (a, label) ->
                    // [icon] is where the tile's picture comes from now; [library] whether the icon
                    // library has one for this app, which the phone can pick instead.
                    val icon = when {
                        CustomIcons.has(a.key) -> "custom"
                        IconLibrary.has(a.key) && AppCatalog.usesLibrary(a.key) -> "library"
                        else -> "own"
                    }
                    put(JSONObject().put("key", a.key).put("label", label).put("default", a.label).put("name", AppNames.of(a.key) ?: "")
                        .put("custom", CustomIcons.saved(a.key)).put("library", IconLibrary.has(a.key)).put("icon", icon)
                        .put("choices", libraryChoices(a.key, icon == "library"))
                        .put("stamp", CustomIcons.stamp(a.key) + IconLibrary.stamp(a.key) + icon.hashCode()))
                }
            })
            .put("layout", layoutState())
            .put("devices", JSONArray().apply { SourceDevice.entries.forEach { put(JSONObject().put("key", it.key).put("label", context.getString(it.label))) } })
            .put("inputs", JSONArray().apply {
                // Every input Home knows of, for pinning to Home from the phone.
                AppCatalog.sources.forEach { src ->
                    val look = SourceLooks.of(src.id)
                    put(JSONObject().put("id", src.id).put("port", src.label).put("device", src.deviceName ?: "")
                        .put("name", look?.let { it.name ?: it.device?.let { d -> context.getString(d.label) } } ?: "")
                        .put("pinned", src.id in AerialSettings.pinnedSources))
                }
            })
            .put("folders", JSONArray().apply {
                AppCatalog.folders.forEach { e ->
                    val f = e.folder ?: return@forEach
                    put(JSONObject().put("id", f.id).put("key", e.key).put("name", f.name).put("count", f.apps.size).put("stamp", e.art.hashCode()))
                }
            })
            .put("weather", JSONObject().apply {
                put("place", Weather.place ?: "")
                put("region", Weather.region ?: "")
                put("chosen", Weather.chosen)
                Weather.now?.let { put("celsius", it.celsius); put("kind", it.kind.name.lowercase()); put("day", it.day) }
            })
            .put("liveSources", buildLiveSources())
            // 关注开播列表(只读, 不进自定义源持久化/排序/隐藏); 与自定义源同组下发, 手机端分两段渲染。
            .put("followSources", buildFollowSources())
            // 关注组首轮头像下载是否结束(含失败): 未结束前手机端关注页先不显示卡片, 等齐再淡入。
            .put("followAvatarsReady", HomeViewModel.instance?.followAvatarsReady ?: false)
            // B 站登录态: 手机端直播画质/切换过渡等需登录项据此置灰。
            .put("loggedIn", BiliAccount.loggedIn)
            // 直播筛选组(custom/follow), 与手机端选项卡双端同步; TV 偏好为权威。
            .put("liveTab", AerialSettings.liveTab)
            .put("selectedLiveId", context.getSharedPreferences("live_sources", Context.MODE_PRIVATE).getString("selected_id", "preset_0"))
            .put("focusLiveId", HomeViewModel.instance?.focusedLiveId ?: "")
            // 主屏遥控器当前停留的应用/源/文件夹卡片 key; 供手机应用菜单标出焦点卡。
            .put("focusAppKey", HomeViewModel.instance?.focusedAppKey ?: "")
            // 电视端当前打开的文件夹 id: 文件夹浮层盖着时焦点落在内部应用, 主网格入口要靠这个字段保持描边,
            // 对齐电视端本机「关闭文件夹回到该卡」的选中态。
            .put("openFolderId", (HomeViewModel.instance?.overlay as? app.orchard.tv.Overlay.Folder)?.id ?: "")
            // 正在播放的源: 播放器在播才给 currentLiveSourceId, 否则空串; 供手机端区分「在看 / 焦点在预览卡 / 完全没看」三态。
            .put("playingLiveId", if (HomeViewModel.instance?.livePlaying == true) HomeViewModel.instance?.currentLiveSourceId ?: "" else "")
            // 刚选中、还在等新流开播提交的源; 非空表示正在切源, 手机端切换期间不重新挂载/起流旧路。
            .put("pendingLiveId", HomeViewModel.instance?.pendingLiveSourceId ?: "")
            // 预览遮罩加载中(蓝胶囊)真实亮灭; 与待挂起目标解耦, 冷启动/切源/缓冲期都为真, 供 H5 加载角标对齐触发时机。
            .put("liveLoading", HomeViewModel.instance?.liveLoading == true)
            // 真正出帧在播的源: 新流开播成功(onSwitched)且在播才给 current; 手机端等这一路就绪后再加载, 不在电视 pending 起流期抢跑新源。
            .put("readyLiveId", if (HomeViewModel.instance?.liveActuallyPlaying == true) HomeViewModel.instance?.currentLiveSourceId ?: "" else "")
            // 电视直给模式: 仅在当前在播源一致时, 把电视探速排好的有序候选流下发给手机端。
            .put("liveStreams", JSONObject().apply {
                val vm = HomeViewModel.instance
                if (vm?.liveActuallyPlaying == true && LiveStreamShare.sourceId == vm.currentLiveSourceId) {
                    val arr = JSONArray()
                    LiveStreamShare.urls.forEach { arr.put(it) }
                    put(LiveStreamShare.sourceId, arr)
                }
            })
    }

    /** 生效图标的文件修改时间: 换图后时间戳变, 前端图标 URL 带新 stamp 破缓存; 走内置图为 0。 */
    private fun liveIconStamp(id: String): Long =
        app.orchard.tv.apps.LiveAvatar.resolve(context, id)?.let { it.lastModified() } ?: 0L

    private fun buildLiveSources(): JSONArray {
        // 单台直播画质: 当前生效档(高亮用) + 候选档。档位只取本次运行接口解析到的真实 accept_qn,
        // 没取到就不下发档位(前端不画画质卡), 不再用兜底三档凑成固定的四档。
        // bili/status 与电视端菜单同口径: 非 B 站流、未开播的房不提供画质调整。
        val vmSources = HomeViewModel.instance?.liveSources.orEmpty()
        fun qualityBlock(id: String, url: String): JSONObject {
            val bili = isBilibiliUrl(url)
            val status = vmSources.find { it.id == id }?.liveStatus ?: 0
            val cached = if (bili) LiveQualityOptions.cachedOptions(id) else null
            val fixed = (cached ?: emptyList()).filter { it != LiveQualityOptions.AUTO_QN }
            val qns = if (fixed.size >= 2) fixed + LiveQualityOptions.AUTO_QN else fixed
            val current = AerialSettings.effectiveLiveQn(id)
            // 选中档与电视端菜单一致: 自动档原样; 全局兜底 0 取最高固定档; 其余取不超过当前档的最高档。
            val selected = when {
                current == LiveQualityOptions.AUTO_QN -> LiveQualityOptions.AUTO_QN
                current == 0 -> fixed.firstOrNull() ?: 0
                fixed.contains(current) -> current
                else -> fixed.filter { it <= current }.maxOrNull() ?: fixed.firstOrNull() ?: 0
            }
            val arr = JSONArray()
            qns.forEach { q -> arr.put(JSONObject().put("value", q).put("label", LiveQualityOptions.label(q))) }
            return JSONObject().put("qn", selected).put("qns", arr).put("bili", bili).put("status", status)
        }
        return try {
            val presets = listOf(
                Triple("preset_0", "央视网", "https://b23.tv/oJgZJqv"),
                Triple("preset_1", "央视频", "https://b23.tv/anI3d9f"),
                Triple("preset_2", "央视网快看", "https://b23.tv/zxbwWNq"),
                Triple("preset_3", "快看", "https://b23.tv/efy30LE"),
                Triple("preset_4", "东方明珠", "https://b23.tv/djN4x6N"),
                Triple("preset_5", "我就是邓子", "https://b23.tv/7HCyKBv"),
            )
            val prefs = context.getSharedPreferences("live_sources", Context.MODE_PRIVATE)
            val hidden = prefs.getStringSet("hidden", emptySet()) ?: emptySet()
            val overrides = org.json.JSONObject(prefs.getString("overrides", "{}") ?: "{}")
            val presetUrls = presets.map { it.third }.toSet()

            val all = mutableListOf<JSONObject>()
            presets.forEach {
                val ov = overrides.optJSONObject(it.first)
                val name = ov?.optString("name")?.takeIf { n -> n.isNotEmpty() } ?: it.second
                val url = ov?.optString("url")?.takeIf { u -> u.isNotEmpty() } ?: it.third
                val qb = qualityBlock(it.first, url)
                all.add(JSONObject().put("id", it.first).put("name", name).put("url", url)
                    .put("custom", ov?.optString("name")?.takeIf { n -> n.isNotEmpty() } ?: "")
                    .put("default", it.second)
                    .put("preset", true).put("hidden", it.first in hidden)
                    .put("iconStamp", liveIconStamp(it.first))
                    .put("iconMode", app.orchard.tv.apps.LiveAvatar.iconMode(context, it.first))
                    .put("hasAvatar", app.orchard.tv.apps.LiveAvatar.hasAvatar(context, it.first))
                    .put("hasOwn", app.orchard.tv.apps.LiveAvatar.hasUpload(context, it.first))
                    .put("qn", qb["qn"]).put("qns", qb["qns"]).put("bili", qb["bili"]).put("status", qb["status"]))
            }
            val list = org.json.JSONArray(prefs.getString("custom_list", "[]") ?: "[]")
            for (i in 0 until list.length()) {
                val o = list.getJSONObject(i)
                if (o.getString("url") in presetUrls) continue
                val qb = qualityBlock(o.getString("id"), o.getString("url"))
                all.add(JSONObject().put("id", o.getString("id")).put("name", o.getString("name"))
                    .put("custom", o.optString("custom", ""))
                    .put("url", o.getString("url")).put("preset", false)
                    .put("upName", app.orchard.tv.apps.LiveAvatar.cachedName(context, o.getString("id")) ?: "")
                    .put("iconStamp", liveIconStamp(o.getString("id")))
                    .put("iconMode", app.orchard.tv.apps.LiveAvatar.iconMode(context, o.getString("id")))
                    .put("hasAvatar", app.orchard.tv.apps.LiveAvatar.hasAvatar(context, o.getString("id")))
                    .put("hasOwn", app.orchard.tv.apps.LiveAvatar.hasUpload(context, o.getString("id")))
                    .put("hidden", o.getString("id") in hidden)
                    .put("qn", qb["qn"]).put("qns", qb["qns"]).put("bili", qb["bili"]).put("status", qb["status"]))
            }

            val savedOrder = prefs.getString("order", null)?.split(",")?.filter { it.isNotEmpty() } ?: emptyList()
            val ordered = mutableListOf<JSONObject>()
            savedOrder.forEach { id ->
                all.find { it.getString("id") == id }?.let { ordered.add(it) }
            }
            all.forEach { if (it.getString("id") !in savedOrder) ordered.add(it) }

            JSONArray().apply { ordered.forEach { put(it) } }
        } catch (e: Exception) {
            JSONArray()
        }
    }

    /** 关注开播列表: 只读源, 不允许改名/换图标/隐藏/删除/排序; 字段对齐自定义源, 供手机端分组渲染。 */
    private fun buildFollowSources(): JSONArray {
        val arr = JSONArray()
        return try {
            HomeViewModel.instance?.followSources?.forEach { s ->
                // 关注房轮询不解析 accept_qn(未在看时本地缓存恒空), 档位对齐电视端菜单 LiveQualityOptions.options():
                // 缓存空回退常见档, 否则手机端详情页拿不到候选档、画质卡整块不显示。
                val fixed = LiveQualityOptions.options(s.id).filter { it != LiveQualityOptions.AUTO_QN }
                val qns = if (fixed.size >= 2) fixed + LiveQualityOptions.AUTO_QN else fixed
                val current = AerialSettings.effectiveLiveQn(s.id)
                val selected = when {
                    current == LiveQualityOptions.AUTO_QN -> LiveQualityOptions.AUTO_QN
                    current == 0 -> fixed.firstOrNull() ?: 0
                    fixed.contains(current) -> current
                    else -> fixed.filter { it <= current }.maxOrNull() ?: fixed.firstOrNull() ?: 0
                }
                val qnArr = JSONArray()
                qns.forEach { q -> qnArr.put(JSONObject().put("value", q).put("label", LiveQualityOptions.label(q))) }
                arr.put(JSONObject()
                    .put("id", s.id).put("name", s.name).put("url", s.url)
                    .put("status", s.liveStatus).put("online", s.online).put("area", s.area)
                    .put("iconStamp", liveIconStamp(s.id))
                    .put("hasAvatar", app.orchard.tv.apps.LiveAvatar.hasAvatar(context, s.id))
                    .put("isFollow", true).put("hidden", false)
                    .put("bili", true).put("qn", selected).put("qns", qnArr))
            }
            arr
        } catch (e: Exception) {
            JSONArray()
        }
    }

    /** Home in order, each folder's apps and the hidden apps, by the names Home shows. */
    private fun layoutState(): JSONObject {
        fun tile(e: AppEntry) = JSONObject().put("key", e.key).put("label", e.label)
            .put("kind", when { e.folder != null -> "folder"; e.source != null -> "source"; else -> "app" })
            // Folder and input art changes without a picture from the phone (contents, chosen
            // device), an app's with the icon library too.
            .put("stamp", if (e.folder != null || e.source != null) e.art.hashCode().toLong() else CustomIcons.stamp(e.key) + IconLibrary.stamp(e.key))
            .apply { e.folder?.let { put("id", it.id) }; e.source?.let { put("port", it.label) } }
            // 该卡片是不是当前开机目标, 供手机气泡给出选中态。
            .put("boot", e.source?.let { it.id == AerialSettings.bootSource } ?: (e.key == AerialSettings.bootApp))
            // 是否为直播预览触发应用(仅普通已安装应用, 信号源/文件夹/快捷方式不参与)。
            .put("liveApp", e.source == null && e.folder == null && e.shortcut == null && e.key in AerialSettings.liveAppPackages)
        val folders = JSONObject()
        AppCatalog.folderApps.forEach { (id, apps) -> folders.put(id, JSONArray().apply { apps.forEach { put(tile(it)) } }) }
        // The phone shows its own PIN gate in front of the hidden list and only asks for the
        // layout once the PIN has been checked, so the names are sent even while the TV is locked
        // (4.21: the phone could not see or bring back a hidden app at all before).
        val locked = AerialSettings.locked
        return JSONObject()
            .put("home", JSONArray().apply { AppCatalog.home.forEach { put(tile(it)) } })
            .put("folders", folders)
            .put("hidden", JSONArray().apply { AppCatalog.hiddenApps.forEach { put(tile(it)) } })
            .put("hiddenCount", AppCatalog.hiddenApps.size)
            .put("columns", AerialSettings.homeColumns)
            .put("locked", locked)
            .put("ready", AppCatalog.layout != null)
    }

    /**
     * One step of arranging Home from the phone: [op] is move, movein, hide, unhide, folder (into
     * [folder], or a new one when it is empty), unfolder or ungroup. Done on the main thread before
     * answering, so the state sent back shows it.
     */
    private fun layout(f: Map<String, String>): Response {
        val ops = AppCatalog.layout ?: return json(state().put("saved", false))
        val key = f["key"].orEmpty()
        val target = f["target"].orEmpty()
        val folder = f["folder"].orEmpty()
        val known = (AppCatalog.home + AppCatalog.folderApps.values.flatten() + AppCatalog.hiddenApps).map { it.key }.toSet()
        val step: (() -> Unit)? = when (f["op"]) {
            "move" -> if (key in known && target in known) ({ ops.move(key, target) }) else null
            "movein" -> if (key in known && target in known) ({ ops.moveInFolder(key, target) }) else null
            "hide" -> if (key in known) ({ ops.hide(key) }) else null
            "unhide" -> if (key in known) ({ ops.unhide(key) }) else null
            "folder" -> if (key in known && !key.startsWith(FOLDER_KEY_PREFIX)) ({ ops.toFolder(key, folder.ifEmpty { null }) }) else null
            "unfolder" -> if (key in known) ({ ops.outOfFolder(key) }) else null
            "ungroup" -> if (folder in AppCatalog.folderApps) ({ ops.ungroup(folder) }) else null
            else -> null
        }
        if (step != null) runBlocking(Dispatchers.Main) { step() }
        return json(state().put("saved", step != null))
    }

    /** An app on the TV or a pinned input: the only tiles a picture may be sent for. */
    /** An app, a firmware shortcut such as Xiaomi's children's mode (issue #530), or a pinned input. */
    private fun installed(pkg: String) =
        pkg.isNotEmpty() && (AppCatalog.loaded.any { it.key == pkg } || AppCatalog.pinnedSources.any { it.key == pkg })

    /** The tile as Home shows it; with [own], as the app's own art would draw it. */
    private fun tile(pkg: String, own: Boolean = false, previewCustom: Boolean = false): Response {
        val tileStart = SystemClock.elapsedRealtime()
        val app = (AppCatalog.pinnedSources + AppCatalog.loaded + AppCatalog.folders).firstOrNull { it.key == pkg } ?: return text(Response.Status.NOT_FOUND, "")
        val isApp = app.source == null && app.folder == null
        val library = isApp && !own && IconLibrary.has(pkg)
        // 缓存键带上 art 哈希与自定义/图标库 stamp: 换图后 stamp 变, 旧条目自然失效。
        val artStamp = app.art.hashCode()
        val imgStamp = CustomIcons.stamp(pkg) + IconLibrary.stamp(pkg)
        val tileKey = "$pkg|$own|$previewCustom|$artStamp|$imgStamp"
        tileCache[tileKey]?.let { cached ->
            return newFixedLengthResponse(Response.Status.OK, "image/jpeg", ByteArrayInputStream(cached), cached.size.toLong()).apply {
                addHeader("Cache-Control", "max-age=300")
            }
        }
        val picked = when {
            own || !isApp -> null
            previewCustom -> CustomIcons.loadSaved(pkg)
            else -> CustomIcons.load(pkg) ?: if (library && AppCatalog.usesLibrary(pkg)) IconLibrary.load(pkg) else null
        }
        val bmp = picked?.let { p ->
            // 用户上传 / 图标库图片统一居中裁剪到 16:9 成品规格; 系统与自有 art 仍走原生 TileArt 渲染。
            Images.cover(p, Images.ICON_W, Images.ICON_H).also { if (it !== p) p.recycle() }
        } ?: run {
            // The app's own art when asked for, or when the library has a picture it does not use.
            val art = if (isApp && (own || library)) AppCatalog.ownArt(context, app) ?: app.art else app.art
            TileArtFactory.flatten(art)
        }
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
        bmp.recycle()
        val bytes = out.toByteArray()
        synchronized(tileCache) {
            tileCache[tileKey] = bytes
            while (tileCache.size > 48) tileCache.remove(tileCache.keys.first())
        }
        val tileMs = SystemClock.elapsedRealtime() - tileStart
        if (tileMs > 100) DiagLog.i("手机 tile 慢 ${pkg} 源=${if (picked != null) "img" else "flatten"} ${tileMs}ms ${bytes.size}B")
        return newFixedLengthResponse(Response.Status.OK, "image/jpeg", ByteArrayInputStream(bytes), bytes.size.toLong()).apply {
            // 短缓存: 图标是同一渲染结果, 预热/二次渲染命中缓存; 自定义图标更换后 URL 带新 stamp 自动破缓存。
            addHeader("Cache-Control", "max-age=300")
        }
    }

    /** 一张候选卡片的封面, 供手机端儿童与长辈窗口用。 */
    private fun kidsArt(key: String): Response {
        val e = AppCatalog.kidsCandidates.firstOrNull { it.key == key } ?: return text(Response.Status.NOT_FOUND, "")
        val bmp = TileArtFactory.flatten(e.art)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
        bmp.recycle()
        val bytes = out.toByteArray()
        return newFixedLengthResponse(Response.Status.OK, "image/jpeg", ByteArrayInputStream(bytes), bytes.size.toLong()).apply {
            addHeader("Cache-Control", "max-age=300")
        }
    }

    /**
     * The icon library's pictures of an app on this TV, the default first: [id], [by] (the source's
     * names: "name" and a name per language) and [on] for the one its tile uses ([inUse]: the tile
     * uses the library at all).
     */
    private fun libraryChoices(pkg: String, inUse: Boolean) = JSONArray().apply {
        val on = IconLibrary.chosen(pkg)?.id
        val borrowed = IconLibrary.borrowed(pkg)
        IconLibrary.choices(pkg).forEach { c ->
            put(JSONObject().put("id", c.id).put("by", IconLibrary.credits.optJSONObject(c.by) ?: JSONObject())
                .put("on", inUse && borrowed == null && c.id == on))
        }
        // Another app's picture given to this one: listed too, with the app it is from.
        borrowed?.let { (from, c) ->
            if (IconLibrary.file(pkg, c.id) == null) return@let
            put(JSONObject().put("id", c.id).put("from", from).put("by", IconLibrary.credits.optJSONObject(c.by) ?: JSONObject())
                .put("on", inUse && c.id == on))
        }
    }

    /**
     * The whole icon library for the phone page's picker (issue #1486): each app's pictures by
     * their place on the website, which the phone loads from there; the TV has only its own apps'.
     */
    private fun libraryCatalog(): JSONObject = JSONObject()
        .put("base", IconLibrary.PICTURES)
        .put("apps", JSONArray().apply {
            IconLibrary.catalog().toSortedMap().forEach { (pkg, choices) ->
                put(JSONObject().put("app", pkg).put("choices", JSONArray().apply {
                    choices.forEach { put(JSONObject().put("id", it.id).put("p", it.path)) }
                }))
            }
        })

    /** The icon library's picture of an app, as downloaded: [choice]'s, or the one its tile uses. */
    private fun libraryPicture(pkg: String, choice: String?): Response {
        val f = IconLibrary.file(pkg, choice) ?: return text(Response.Status.NOT_FOUND, "")
        val type = if (f.name.endsWith(".png")) "image/png" else "image/jpeg"
        return newFixedLengthResponse(Response.Status.OK, type, f.inputStream(), f.length()).apply {
            addHeader("Cache-Control", "max-age=600")
        }
    }

    private fun icon(session: IHTTPSession): Response {
        if (tooLarge(session)) return text(Response.Status.BAD_REQUEST, "too large")
        val files = HashMap<String, String>()
        session.parseBody(files)
        val pkg = session.parameters["app"]?.firstOrNull().orEmpty()
        if (!installed(pkg)) return text(Response.Status.BAD_REQUEST, "unknown app")
        val f = files.values.map(::File).firstOrNull { it.exists() && it.length() > 0 }
            ?: return text(Response.Status.BAD_REQUEST, "no picture")
        val saved = f.inputStream().use { CustomIcons.save(pkg, it, context.cacheDir) }
        if (saved) onMain { CustomIcons.changed() }
        return json(state().put("saved", saved))
    }

    /** 手机页的 B 站二维码: 就一张黑白 PNG, 与电视面板同一份登录链接。 */
    private fun biliQr(): Response {
        val url = BiliPhone.qrUrl ?: return text(Response.Status.NOT_FOUND, "")
        val bmp = qr(url, scale = 10)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        val bytes = out.toByteArray()
        return newFixedLengthResponse(Response.Status.OK, "image/png", ByteArrayInputStream(bytes), bytes.size.toLong()).apply {
            addHeader("Cache-Control", "no-cache, no-store, must-revalidate")
        }
    }

    private fun thumb(idRaw: String, params: Map<String, List<String>>? = null): Response {
        val thumbStart = SystemClock.elapsedRealtime()
        val id = java.net.URLDecoder.decode(idRaw, "UTF-8")
        val w = params?.get("w")?.firstOrNull()?.toIntOrNull()
        val h = params?.get("h")?.firstOrNull()?.toIntOrNull()
        val hd = w != null && h != null
        val hdKey = if (hd) "$id|$w|$h|${Wallpapers.pictureVersion}" else null
        if (hdKey != null) thumbHDCache[hdKey]?.let { cached ->
            return newFixedLengthResponse(Response.Status.OK, "image/jpeg", ByteArrayInputStream(cached), cached.size.toLong()).apply {
                addHeader("Cache-Control", "max-age=600")
            }
        }
        val bmp = (if (hd) Wallpapers.thumbHD(id, w, h) else Wallpapers.thumbnail(id))
            ?: return text(Response.Status.NOT_FOUND, "")
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 88, out)
        val bytes = out.toByteArray()
        if (hdKey != null) synchronized(thumbHDCache) {
            thumbHDCache[hdKey] = bytes
            while (thumbHDCache.size > 3) thumbHDCache.remove(thumbHDCache.keys.first())
        }
        val thumbMs = SystemClock.elapsedRealtime() - thumbStart
        if (thumbMs > 100) DiagLog.i("手机 thumb 慢 $id ${if (hd) "HD ${w}x${h}" else "thumb"} ${thumbMs}ms ${bytes.size}B")
        return newFixedLengthResponse(Response.Status.OK, "image/jpeg", ByteArrayInputStream(bytes), bytes.size.toLong()).apply {
            addHeader("Cache-Control", "max-age=600")
        }
    }

    /** 把本机用户视频的 mp4 交给手机页大图内嵌播放; 合集轮播只取当前生效成员子集, 并支持 Range 分段(206)。 */
    private fun videoFile(session: IHTTPSession, raw: String): Response {
        val films = if (raw == Wallpapers.VIDEOS) Wallpapers.orderedVideos() else ScreensaverVideos.all(context)
        val film = when {
            raw == Wallpapers.VIDEOS -> {
                val spot = Wallpapers.videoSpot()?.first
                films.firstOrNull { it.id == spot } ?: films.firstOrNull()
            }
            else -> films.firstOrNull { it.id == raw.removePrefix(Wallpapers.VIDEO_PREFIX) }
        }
        val file = film?.file?.takeIf { it.isFile && it.length() > 0 } ?: return text(Response.Status.NOT_FOUND, "")
        val total = file.length()

        val range = session.headers["range"]
        if (range != null && range.startsWith("bytes=")) {
            val spec = range.removePrefix("bytes=")
            val dash = spec.indexOf('-')
            val startRaw = if (dash > 0) spec.substring(0, dash) else null
            val endRaw = if (dash >= 0 && dash < spec.length - 1) spec.substring(dash + 1) else null
            var start = startRaw?.toLongOrNull()
            var end = endRaw?.toLongOrNull()
            if (start == null && end != null) start = (total - end).coerceAtLeast(0) // 末段: bytes=-N
            if (end == null) end = total - 1
            if (start != null && end >= start && start < total) {
                val e = minOf(end, total - 1)
                val length = e - start + 1
                val stream = FileInputStream(file).apply { channel.position(start) }
                return newFixedLengthResponse(Response.Status.PARTIAL_CONTENT, "video/mp4", stream, length).apply {
                    addHeader("Content-Range", "bytes $start-$e/$total")
                    addHeader("Accept-Ranges", "bytes")
                    addHeader("Cache-Control", "max-age=600")
                }
            }
            return newFixedLengthResponse(Response.Status.RANGE_NOT_SATISFIABLE, "video/mp4", ByteArrayInputStream(ByteArray(0)), 0).apply {
                addHeader("Content-Range", "bytes */$total")
                addHeader("Accept-Ranges", "bytes")
            }
        }

        return newFixedLengthResponse(Response.Status.OK, "video/mp4", FileInputStream(file), total).apply {
            addHeader("Cache-Control", "max-age=600")
            addHeader("Accept-Ranges", "bytes")
        }
    }

    private fun liveFrame(idRaw: String): Response {
        val id = idRaw.substringBefore('?')
        // 垫图优先房间封面原图; 流帧快照仅 TextureView 通路抓得到, 再退回预生成的模糊垫图。
        runCatching { app.orchard.tv.apps.LiveAvatar.ensureBlur(context, id) }
        val cover = app.orchard.tv.apps.LiveAvatar.coverFile(context, id).takeIf { it.exists() }
        val snapshot = if (AerialSettings.surfaceViewRender) null
        else app.orchard.tv.apps.LiveAvatar.frameFile(context, id).takeIf { it.exists() }
        val file = cover
            ?: snapshot
            ?: app.orchard.tv.apps.LiveAvatar.blurFile(context, id).takeIf { it.exists() }
            ?: return text(Response.Status.NOT_FOUND, "")
        val bytes = file.readBytes()
        return newFixedLengthResponse(Response.Status.OK, "image/jpeg", ByteArrayInputStream(bytes), bytes.size.toLong()).apply {
            addHeader("Cache-Control", "no-store")
        }
    }

    private fun liveIcon(idRaw: String, session: IHTTPSession? = null): Response {
        val id = idRaw.substringBefore('?')
        val params = session?.parameters
        val qs = session?.queryParameterString
        // GET 的 query 串在 queryParameterString, parameters 主要是 POST 表单; 两处合并取值, 避免 query 参数取不到。
        fun qp(key: String): String? = params?.get(key)?.firstOrNull()?.takeIf { it.isNotEmpty() } ?: queryOf(qs, key).ifEmpty { null }
        val forcedBuiltin = qp("forced") == "builtin"
        // 候选预览按来源取图: avatar 只取主播头像缓存, own 只取上传图; 缺省仍按当前模式解析。
        val previewMode = qp("mode")
        // trim=1: 顶部待播海报用, 裁掉内置白底横标的大片留白, 让 logo 在 16:9 窗内完整居中且尽量大; 网格/详情仍用原图口径。
        val trimIcon = qp("trim") == "1"
        val cacheKey = if (trimIcon) "$id#trim" else id
        // 按图标来源模式解析: 上传 > 主播头像 > 内置图(各模式见 LiveAvatar 说明); forced=builtin 用于候选列表预览内置图。
        if (!forcedBuiltin) {
            val file = when (previewMode) {
                app.orchard.tv.apps.LiveAvatar.MODE_AVATAR -> app.orchard.tv.apps.LiveAvatar.file(context, id)
                app.orchard.tv.apps.LiveAvatar.MODE_OWN -> app.orchard.tv.apps.LiveAvatar.uploadFile(context, id)
                else -> app.orchard.tv.apps.LiveAvatar.resolve(context, id)
            }
            file?.let { file ->
                if (file.exists()) {
                    // 上传图 / 主播头像统一居中裁剪到 16:9 成品规格, 与内置海报、各展示位置口径一致; 解码失败再兜底原样字节。
                    val poster = Images.decodeCover(file, Images.ICON_W, Images.ICON_H)
                    if (poster != null) {
                        val out = ByteArrayOutputStream()
                        poster.compress(Bitmap.CompressFormat.JPEG, 85, out)
                        poster.recycle()
                        val bytes = out.toByteArray()
                        return newFixedLengthResponse(Response.Status.OK, "image/jpeg", ByteArrayInputStream(bytes), bytes.size.toLong()).apply {
                            addHeader("Cache-Control", "public, max-age=86400")
                        }
                    }
                    val bytes = file.readBytes()
                    // 与内置图标一样可缓存: 之前 no-store 会让手机端每次重建网格都重新取图解码,
                    // 自定义卡片图标反复闪烁。换图后文件时间戳变, 前端 URL 带新 stamp 自动破缓存。
                    return newFixedLengthResponse(Response.Status.OK, "image/jpeg", ByteArrayInputStream(bytes), bytes.size.toLong()).apply {
                        addHeader("Cache-Control", "public, max-age=86400")
                    }
                }
            }
        }
        val baseRes = when (id) {
            "preset_0" -> "live_cctv"
            "preset_1" -> "live_yangshipin"
            "preset_2" -> "live_cctvkuikan"
            "preset_3" -> "live_kuikan"
            "preset_4" -> "live_dongfangmingzhu"
            "preset_5" -> "live_dengzi"
            else -> return text(Response.Status.NOT_FOUND, "")
        }
        // 六张内置图统一预置 16:9 海报成品(res live_*_poster.png): 网格/详情/候选/顶部各处都直出同一张成品;
        // 仅当某内置图无成品时回退原图, 再按 trim 运行时裁边。
        var resId = context.resources.getIdentifier("${baseRes}_poster", "drawable", context.packageName)
        var usePoster = false
        if (resId != 0) {
            usePoster = true
        } else {
            resId = context.resources.getIdentifier(baseRes, "drawable", context.packageName)
        }
        if (resId == 0) return text(Response.Status.NOT_FOUND, "")
        // 命中内存缓存就直出, 不再重复解码压缩。
        liveIconCache[cacheKey]?.let { bytes ->
            return newFixedLengthResponse(Response.Status.OK, "image/jpeg", ByteArrayInputStream(bytes), bytes.size.toLong()).apply {
                addHeader("Cache-Control", "public, max-age=86400")
            }
        }
        val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeResource(context.resources, resId, opts)
        opts.inSampleSize = (opts.outWidth / 480).coerceAtLeast(1)
        opts.inJustDecodeBounds = false
        val raw = android.graphics.BitmapFactory.decodeResource(context.resources, resId, opts)
        val bmp = when {
            usePoster -> raw
            trimIcon -> trimWhiteBorder(raw)
            else -> raw
        }
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 80, out)
        val bytes = out.toByteArray()
        liveIconCache[cacheKey] = bytes
        return newFixedLengthResponse(Response.Status.OK, "image/jpeg", ByteArrayInputStream(bytes), bytes.size.toLong()).apply {
            addHeader("Cache-Control", "public, max-age=86400")
        }
    }

    /** 裁掉白底图四周的纯白边, 按非白像素包围盒留 6% 边距; 非白底满铺图直接原样返回。 */
    private fun trimWhiteBorder(src: android.graphics.Bitmap): android.graphics.Bitmap {
        val w = src.width; val h = src.height
        var l = w; var t = h; var r = -1; var b = -1
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val c = px[row + x]
                val red = c ushr 16 and 0xFF; val green = c ushr 8 and 0xFF; val blue = c and 0xFF
                if (red < 240 || green < 240 || blue < 240) {
                    if (x < l) l = x; if (x > r) r = x
                    if (y < t) t = y; if (y > b) b = y
                }
            }
        }
        if (r < l || b < t) return src
        val padX = ((r - l) * 0.06).toInt(); val padY = ((b - t) * 0.06).toInt()
        l = (l - padX).coerceAtLeast(0); t = (t - padY).coerceAtLeast(0)
        r = (r + padX).coerceAtMost(w - 1); b = (b + padY).coerceAtMost(h - 1)
        if (r - l < 8 || b - t < 8) return src
        return android.graphics.Bitmap.createBitmap(src, l, t, r - l + 1, b - t + 1)
    }

    private fun upload(session: IHTTPSession): Response {
        if (tooLarge(session)) return text(Response.Status.BAD_REQUEST, "too large")
        val files = HashMap<String, String>()
        session.parseBody(files)
        var added = 0
        // NanoHTTPD stores each part in a temp file; several photos arrive as photo, photo1, photo2...
        files.values.forEach { path ->
            val f = File(path)
            if (f.exists() && f.length() > 0) {
                val id = f.inputStream().use { input -> runBlocking(Dispatchers.Main) { Wallpapers.addPhoto(input) } }
                if (id != null) added++
            }
        }
        return json(state().put("added", added))
    }

    /**
     * One film per request, its bytes as the body and its name in the address. Not through
     * [IHTTPSession.parseBody]: that writes the body to the cache, copies the file part out again and
     * maps the whole body into memory, which a 2 GB film on a 32-bit TV cannot afford (#1164).
     */
    private fun video(session: IHTTPSession): Response {
        val length = session.headers["content-length"]?.toLongOrNull() ?: 0L
        val name = session.parameters["name"]?.firstOrNull().orEmpty()
        val type = session.headers["content-type"]?.split(";")?.firstOrNull().orEmpty()
        DiagLog.i("视频上传: 收到 length=$length name=$name type=$type")
        val imp = try {
            ScreensaverVideos.receive(context, session.inputStream, length, name)
        } catch (t: Throwable) {
            DiagLog.e("视频上传: 接收异常", t)
            VideoImport(null, "store")
        }
        val film = imp.film
        DiagLog.i("视频上传: 结果 saved=${film != null} reason=${imp.reason ?: ""}")
        if (film != null) {
            onMain { Wallpapers.videosChanged() }
            // 6.67 起: 上传的那一刻就交给后台按本机硬件降档。转码慢, 不占这次请求的时间 ——
            // 手机页先拿到"已保存", 转完在电视上原地替换, 下一轮轮播放的就是降过档的片。
            FilmOptimizer.enqueue(context, film.id)
        }
        // A refused or broken film leaves unread bytes behind; do not read them as the next request.
        return json(state().put("saved", film != null).put("reason", imp.reason ?: ""))
            .apply { if (film == null) closeConnection(true) }
    }

    // NanoHTTPD writes the whole body to the cache before we see it; keep a stray or hostile
    // upload from filling the TV's storage (#57).
    private fun tooLarge(session: IHTTPSession): Boolean =
        (session.headers["content-length"]?.toLongOrNull() ?: 0L) > MAX_UPLOAD

    private fun form(session: IHTTPSession): Map<String, String> {
        session.parseBody(HashMap())
        return session.parameters.mapValues { it.value.firstOrNull().orEmpty() }
    }

    private fun onMain(block: () -> Unit) = runBlocking(Dispatchers.Main) { block() }

    /**
     * The parental PIN, from the phone. Five wrong in a row and none is taken for a minute, so that
     * the 10 000 four-digit PINs cannot be tried from a phone in a few minutes.
     */
    private fun pinOk(pin: String?): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (pin.isNullOrEmpty() || now < pinRestUntil) return false
        if (AerialSettings.pinMatches(pin)) { pinMisses = 0; return true }
        if (++pinMisses >= 5) { pinMisses = 0; pinRestUntil = now + 60_000L }
        return false
    }
    @Volatile private var pinMisses = 0
    @Volatile private var pinRestUntil = 0L

    /** Kids and Elders mode as the page shows it: on or not, the day's time, a lock. */
    private fun kidsState(): JSONObject {
        val r = Restricted
        val now = System.currentTimeMillis()
        return JSONObject()
            .put("enabled", r.enabled)
            .put("suspended", r.suspended)
            .put("active", r.active)
            .put("kind", r.kind.key)
            .put("pinSet", AerialSettings.pinSet)
            .put("pinArrows", AerialSettings.pinArrows)
            .put("usedMin", r.usage.usedMs / 60_000L)
            .put("limitMin", r.limitToday(now))
            .put("allowUntil", r.usage.allowUntil.takeIf { it > now } ?: 0L)
            .put("lock", when (r.lock) { is KidsLock.Break -> "break"; KidsLock.DayUsed -> "day"; KidsLock.Late -> "late"; null -> "" })
            .put("startMinute", r.rules.startMinute)
            .put("endMinute", r.rules.endMinute)
            // The whole setup, for the page's editor; changing it takes the PIN.
            .put("blockOthers", r.blockOthers)
            .put("guard", HomeGuardService.isRunning)
            .put("weekdayMinutes", r.rules.weekdayMinutes)
            .put("weekendMinutes", r.rules.weekendMinutes)
            .put("breakEvery", r.rules.breakEvery)
            .put("breakMinutes", r.rules.breakMinutes)
            .put("allowed", JSONArray(r.allowed))
            .put("candidates", JSONArray().apply {
                AppCatalog.kidsCandidates.forEach { e ->
                    put(JSONObject().put("key", e.key).put("label", e.label).put("source", e.source != null))
                }
            })
    }

    /**
     * The mode set up from the phone, all at once: who it is for, other apps, any number of
     * minutes, any window, the break, the tiles in order (keys one per line) and on or off.
     * Turned on here it starts at once: the parent is not at the TV. Nothing is kept unless all
     * of it is valid.
     */
    private fun kidsConfig(f: Map<String, String>): Response {
        fun int(key: String, default: Int) = f[key]?.trim()?.toIntOrNull() ?: default
        val current = Restricted.rules
        val rules = RestrictedRules(
            weekdayMinutes = int("weekday", current.weekdayMinutes),
            weekendMinutes = int("weekend", current.weekendMinutes),
            startMinute = int("start", current.startMinute),
            endMinute = int("end", current.endMinute),
            breakEvery = int("breakEvery", current.breakEvery),
            breakMinutes = int("breakMinutes", current.breakMinutes),
        )
        val known = AppCatalog.kidsCandidates.mapTo(HashSet()) { it.key }
        val allowed = f["allowed"]?.split('\n')?.map { it.trim() }?.filter { it in known }?.distinct() ?: Restricted.allowed
        val on = f["enabled"]?.let { it == "1" } ?: Restricted.enabled
        val kind = f["kind"]?.let { RestrictedKind.of(it) } ?: Restricted.kind
        if (!rules.valid || (on && allowed.isEmpty())) return json(state().put("saved", false))
        onMain {
            Restricted.chooseKind(kind)
            f["block"]?.let { Restricted.chooseBlockOthers(it == "1") }
            Restricted.chooseRules(rules)
            Restricted.chooseAllowed(allowed)
            if (on != Restricted.enabled) {
                Restricted.chooseEnabled(on)
                if (on) Restricted.start()
            }
            KidsWatch.poke()
            app.orchard.tv.HomeViewModel.notifyRestrictedChanged()
        }
        return json(state().put("saved", true))
    }

    private fun backupFileName(): String =
        "aerial-backup-" + java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US).format(java.util.Date()) + ".zip"

    private fun json(o: JSONObject): Response {
        // 版本握手: 所有接口往返都带本机版本号, 旧页面(还开着上一版 index.html)任意一次
        // 轮询比对不一致即可自行 reload 拉新包这份; prefs/saver 此前不带号, 前端比对被跳过。
        if (!o.has("ver")) o.put("ver", app.orchard.tv.BuildConfig.VERSION_CODE)
        if (!o.has("code")) o.put("code", app.orchard.tv.BuildConfig.VERSION_CODE)
        // 打点: 记录这次往返实际下发的版本号, 下份日志可对照手机标签 PAGE_VER, 判断旧标签
        // 是拿到了新号(应触发 reload)还是浏览器命中缓存旧号(比对相等被跳过)。
        app.orchard.tv.system.DiagLog.i("手机往返: ver=${o.opt("ver")} code=${o.opt("code")}")
        return newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", o.toString()).apply {
            addHeader("Cache-Control", "no-store, no-cache, must-revalidate")
            addHeader("Pragma", "no-cache")
        }
    }

    private fun text(status: Response.Status, msg: String) = newFixedLengthResponse(status, "text/plain; charset=utf-8", msg)

    // 表情图代理缓存: 同一 URL 字节只拉一次; 表情数量有限, 容量封顶防膨胀。
    private val emoteImgCache = java.util.Collections.synchronizedMap(LinkedHashMap<String, ByteArray>(32, 0.75f, true))

    /** 原生拉取表情图字节裸回: 只放行 B 站图床, 避免被当开放代理。 */
    private fun emoteImageResponse(src: String?): Response? = runCatching {
        val u = httpsUrl(src)
        if (u.isBlank()) { DiagLog.i("表情代理: url 为空"); return null }
        val host = URL(u).host
        val okHost = host.endsWith("hdslb.com") || host.endsWith("bilivideo.com") || host.endsWith("bilibili.com")
        if (!okHost) { DiagLog.i("表情代理: 域名放行拒 host=$host"); return null }
        emoteImgCache[u]?.let { bytes ->
            return newFixedLengthResponse(Response.Status.OK, "image/png", ByteArrayInputStream(bytes), bytes.size.toLong())
                .apply { addHeader("Cache-Control", "max-age=300") }
        }
        val c = URL(u).openConnection() as HttpURLConnection
        c.connectTimeout = 6_000; c.readTimeout = 6_000
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36")
        // 不带本地页 Referer(图床对 localhost Referer 回 403); 带 live.bilibili.com 兜底防盗链。
        c.setRequestProperty("Referer", "https://live.bilibili.com/")
        val type = (c.contentType ?: "image/png").substringBefore(';')
        if (!type.startsWith("image/")) { DiagLog.i("表情代理: 非图片回包 type=$type host=$host"); c.disconnect(); return null }
        val bytes = c.inputStream.use { it.readBytes() }
        c.disconnect()
        synchronized(emoteImgCache) {
            emoteImgCache[u] = bytes
            while (emoteImgCache.size > 32) emoteImgCache.remove(emoteImgCache.keys.first())
        }
        DiagLog.i("表情代理: 200 $type ${bytes.size}B host=$host")
        newFixedLengthResponse(Response.Status.OK, type, ByteArrayInputStream(bytes), bytes.size.toLong())
            .apply { addHeader("Cache-Control", "max-age=300") }
    }.getOrNull().also { if (it == null) DiagLog.i("表情代理: 失败 url=${src ?: "-"}") }

    /** 从 GET 查询串里取一个参数, 兜住不把 GET 参数放进 parms 的 NanoHTTPD 版本; 值做 URL decode。 */
    private fun queryOf(raw: String?, key: String): String =
        raw?.split('&')
            ?.firstOrNull { it.substringBefore('=') == key }
            ?.substringAfter('=', "")
            ?.let { v -> runCatching { java.net.URLDecoder.decode(v, "UTF-8") }.getOrElse { v } }
            .orEmpty()

    /** 读固定长度的原始请求体, 用在上传之外的小段文本(手机端导入过程)。 */
    private fun readBody(session: IHTTPSession, len: Int): String = runCatching {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(2048)
        var total = 0
        while (total < len) {
            val read = session.inputStream.read(buf)
            if (read <= 0) break
            val take = minOf(read, len - total)
            out.write(buf, 0, take)
            total += take
        }
        String(out.toByteArray(), Charsets.UTF_8)
    }.getOrDefault("")

    /**
     * 一份文本: [download] 为真时作为附件, 文件名带时间戳, 浏览器直接存到手机的下载目录;
     * 否则只回正文, 页面把内容内联显示出来(日志按钮点了不弹下载框, 就是走这条路)。
     */
    private fun textFile(body: String, prefix: String, download: Boolean): Response {
        // 显式按 UTF-8 字节给固定长度响应, 确保下载管理器能读到 Content-Length, 不再显示 -1.0 B。
        val bytes = (body ?: "").toByteArray(Charsets.UTF_8)
        val r = newFixedLengthResponse(Response.Status.OK, "text/plain; charset=utf-8",
            ByteArrayInputStream(bytes), bytes.size.toLong())
        // 标准 Content-Length 在个别 WebView/连接复现下读成 -1; 额外带一个自定义头, 壳优先从它取总量。
        r.addHeader("X-Content-Length", bytes.size.toString())
        if (download) {
            app.orchard.tv.system.DiagLog.i("手机端下载日志: ${body.length} 字符, ${bytes.size} 字节")
            val name = prefix + "-" + java.text.SimpleDateFormat("MMdd-HHmm", java.util.Locale.US)
                .format(java.util.Date()) + ".txt"
            r.addHeader("Content-Disposition", "attachment; filename=\"$name\"")
        }
        return r
    }

    /**
     * 日志导出: 磁盘主体按文件流顺序拼接输出, 不再先在内存拼成十几 MB 的字符串再转字节;
     * 长度预先求和, 响应头可以尽快发出, 避免下载确认弹窗在等待后端拼串期间迟迟不弹出。
     */
    private fun logStream(source: app.orchard.tv.system.DiagLog.LogExport, prefix: String, download: Boolean): Response {
        val streams = ArrayList<InputStream>()
        streams.add(ByteArrayInputStream(source.prefix))
        var total = source.prefix.size.toLong()
        source.files.forEach { f ->
            // 每个磁盘文件前补一行标题(文件名 + 字节数), 与旧版导出格式保持一致。
            val title = ("---- ${f.name} (${f.length()} bytes) ----\n").toByteArray(Charsets.UTF_8)
            streams.add(ByteArrayInputStream(title))
            streams.add(FileInputStream(f))
            total += title.size.toLong() + f.length()
        }
        streams.add(ByteArrayInputStream(source.suffix))
        total += source.suffix.size.toLong()
        val seq = SequenceInputStream(Collections.enumeration(streams))
        val r = newFixedLengthResponse(Response.Status.OK, "text/plain; charset=utf-8", seq, total)
        // 标准 Content-Length 在个别 WebView/连接复现下读成 -1; 额外带一个自定义头, 壳优先从它取总量。
        r.addHeader("X-Content-Length", total.toString())
        if (download) {
            app.orchard.tv.system.DiagLog.i("手机端下载日志: 文件=${source.files.size} 字节=$total")
            val name = prefix + "-" + java.text.SimpleDateFormat("MMdd-HHmm", java.util.Locale.US)
                .format(java.util.Date()) + ".txt"
            r.addHeader("Content-Disposition", "attachment; filename=\"$name\"")
        }
        return r
    }

    /**
     * 整机备份下载。先写一份临时 zip 再发固定长度响应: 浏览器/下载管理器要拿到 Content-Length
     * 才肯显示总大小和进度。临时文件放内部缓存目录, 句柄打开后再删。
     */
    // ---- 备份打包: 一次只打一份, 打完的包在缓存里放 10 分钟供反复取
    private val backupLock = Any()

    @Volatile private var backupReady: File? = null
    @Volatile private var backupReadyAt = 0L
    @Volatile private var backupPacking = false
    @Volatile private var backupInfo = ""
    @Volatile private var backupError: String? = null
    @Volatile private var backupStartedAt = 0L

    private fun backupFresh(): File? {
        val f = backupReady ?: return null
        if (!f.exists() || System.currentTimeMillis() - backupReadyAt > 10 * 60_000L) return null
        return f
    }

    private fun backupPrepare(force: Boolean): Response {
        synchronized(backupLock) {
            if (force && !backupPacking) {
                // 用户要的是这一刻的数据, 十分钟前的旧包不能糊弄过去。
                backupReady?.delete()
                backupReady = null
                backupReadyAt = 0
                backupError = null
            }
            backupFresh()?.let {
                return json(JSONObject().put("state", "ready").put("bytes", it.length()).put("info", backupInfo)
                    .put("ms", (backupReadyAt - backupStartedAt).coerceAtLeast(0)).put("name", backupFileName()))
            }
            if (backupPacking) return json(JSONObject().put("state", "packing").put("bytes", 0))
            backupPacking = true
            backupError = null
            backupInfo = ""
            backupStartedAt = System.currentTimeMillis()
            app.orchard.tv.system.DiagLog.i("手机端导出备份: 开始")
            app.orchard.tv.system.Backup.trace(context, "导出请求: 缓存剩余 " + runCatching {
                android.os.StatFs(context.cacheDir.path).availableBytes
            }.getOrDefault(0L) + " 字节")
            Thread {
                val tmp = File(context.cacheDir, "aerial-backup-ready.zip")
                val out = runCatching {
                    tmp.outputStream().use { app.orchard.tv.system.Backup.export(context, it) }
                }
                synchronized(backupLock) {
                    backupPacking = false
                    out.onSuccess { s ->
                        backupReady = tmp
                        backupReadyAt = System.currentTimeMillis()
                        backupInfo = "${s.prefs} 项设置, ${s.files} 个文件"
                        app.orchard.tv.system.DiagLog.i("手机端导出备份: ${s.prefs} 项设置, ${s.files} 个文件, ${tmp.length()} 字节")
                        app.orchard.tv.system.Backup.trace(context, "导出完成: ${s.prefs} 项设置, ${s.files} 个文件, ${tmp.length()} 字节")
                    }.onFailure {
                        backupError = app.orchard.tv.system.Backup.readable(it)
                        tmp.delete()
                        app.orchard.tv.system.DiagLog.i("手机端导出备份失败: ${it.message}")
                        app.orchard.tv.system.Backup.trace(context, "导出失败: ${android.util.Log.getStackTraceString(it)}")
                    }
                }
            }.apply { name = "backup-pack"; isDaemon = true }.start()
            return json(JSONObject().put("state", "packing").put("bytes", 0))
        }
    }

    private fun backupState(): Response {
        val o = JSONObject()
        val ready = backupFresh()
        when {
            ready != null -> o.put("state", "ready").put("bytes", ready.length()).put("info", backupInfo)
                .put("ms", (backupReadyAt - backupStartedAt).coerceAtLeast(0)).put("name", backupFileName())
            backupPacking -> o.put("state", "packing").put("bytes", 0)
            backupError != null -> o.put("state", "failed").put("error", backupError)
            else -> o.put("state", "idle")
        }
        return json(o)
    }

    private fun backupDownload(): Response {
        // 页面已经等打包完才来取: 直接把现成的文件发出去, 响应头立刻返回, 下载框当场就弹。
        backupFresh()?.let { f ->
            app.orchard.tv.system.DiagLog.i("手机端导出备份: 发送现成包 ${f.length()} 字节")
            val name = backupFileName()
            return newFixedLengthResponse(
                Response.Status.OK,
                "application/zip",
                f.inputStream(),
                f.length(),
            ).apply {
                addHeader("Content-Disposition", "attachment; filename=\"$name\"")
                addHeader("Cache-Control", "no-store")
            }
        }
        app.orchard.tv.system.DiagLog.i("手机端导出备份: 开始")
        val tmp = File.createTempFile("aerial-backup", ".zip", context.cacheDir)
        val summary = runCatching {
            tmp.outputStream().use { app.orchard.tv.system.Backup.export(context, it) }
        }.getOrElse {
            tmp.delete()
            app.orchard.tv.system.DiagLog.i("手机端导出备份失败: ${it.message}")
            app.orchard.tv.system.Backup.trace(context, "导出失败: ${android.util.Log.getStackTraceString(it)}")
            return text(Response.Status.INTERNAL_ERROR, "备份失败: ${app.orchard.tv.system.Backup.readable(it)}")
        }
        app.orchard.tv.system.DiagLog.i("手机端导出备份: ${summary.prefs} 项设置, ${summary.files} 个文件, ${tmp.length()} 字节")
        app.orchard.tv.system.Backup.trace(context, "导出完成: ${summary.prefs} 项设置, ${summary.files} 个文件, ${tmp.length()} 字节")
        val name = backupFileName()
        synchronized(backupLock) {
            backupReady = tmp
            backupReadyAt = System.currentTimeMillis()
        }
        // 句柄先打开再删: Linux 下边读边删是安全的, 不在缓存里留一份副本。
        val stream = tmp.inputStream()
        val length = tmp.length()
        return newFixedLengthResponse(Response.Status.OK, "application/zip", stream, length).apply {
            addHeader("Content-Disposition", "attachment; filename=\"$name\"")
        }
    }

    /** 上传备份包恢复本机。包体直接作为请求体流进来, 不走 multipart: 大包不该先落盘再解一遍。 */
    private fun restoreBackup(session: IHTTPSession): Response {
        // 手机端会带一个随机 id, 恢复后进程要重启, 那条回复可能到不了手机, 它靠这个 id 回查结果。
        val id = session.headers["x-restore-id"].orEmpty()
        // 备份里有照片和影片, 不能按普通上传的 200 MB 卡, 单独给一个更宽松的上限。
        val declared = session.headers["content-length"]?.toLongOrNull() ?: 0L
        val free = runCatching { android.os.StatFs(context.filesDir.path).availableBytes }.getOrDefault(0L)
        app.orchard.tv.system.Backup.trace(
            context,
            "导入请求: 包 $declared 字节, 剩余空间 $free 字节, id=${id.ifEmpty { "-" }}",
        )
        if (declared > MAX_BACKUP) {
            app.orchard.tv.system.Backup.trace(context, "拒绝: 包超过上限 $MAX_BACKUP")
            return text(Response.Status.BAD_REQUEST, "备份包超过 4 GB")
        }
        // 空间不够就别拆: 一半设置已经写进去, 文件写到中途 ENOSPC, 用户看到的是"导入了一半"。
        if (declared > 0 && declared > free) {
            app.orchard.tv.system.Backup.trace(context, "拒绝: 空间不足")
            app.orchard.tv.system.Backup.markRestoreState(context, id, "failed", error = "存储空间不足")
            return text(Response.Status.BAD_REQUEST, "存储空间不足: 需要 $declared 字节, 剩余 $free 字节")
        }
        app.orchard.tv.system.Backup.markRestoreState(context, id, "running")
        val summary = runCatching {
            app.orchard.tv.system.Backup.restore(context, session.inputStream)
        }.getOrElse { e ->
            app.orchard.tv.system.DiagLog.i("手机端导入备份失败: ${e.message}")
            app.orchard.tv.system.Backup.trace(context, "导入失败: ${android.util.Log.getStackTraceString(e)}")
            val reason = app.orchard.tv.system.Backup.readable(e)
            app.orchard.tv.system.Backup.markRestoreState(context, id, "failed", error = reason)
            return text(Response.Status.BAD_REQUEST, "恢复失败: $reason")
        }
        app.orchard.tv.system.DiagLog.i("手机端导入备份: ${summary.prefs} 项设置, ${summary.files} 个文件; 即将重启")
        app.orchard.tv.system.Backup.markRestoreState(context, id, "ok", summary.prefs, summary.files)
        // 先把结果发回去(serve 返回后 NanoHTTPD 才写响应), 留几秒再把进程重启。
        onMain { app.orchard.tv.system.Backup.scheduleRestart(context, delayMs = 5000L) }
        return json(state().put("restored", true).put("prefs", summary.prefs).put("files", summary.files)).apply {
            // 响应写完就关连接: 进程随后自杀, 别让 keep-alive 把手机那头正在读的回复掐断。
            addHeader("Connection", "close")
        }
    }

    /**
     * 手机页发起的那次扫码登录的状态。手机上关掉页面也不影响电视已经登录的凭据:
     * 这里只管"码画出来没有、扫到哪一步", 成功与否以 [BiliAccount] 为准。
     */
    private object BiliPhone {
        @Volatile var phase: String = "idle"     // idle / qr / wait / confirm / ok / expired / failed
        @Volatile var qrUrl: String? = null
        @Volatile private var running = false

        fun reset() {
            phase = "idle"
            qrUrl = null
        }

        fun start() {
            if (running) return
            running = true
            phase = "qr"
            qrUrl = null
            Thread {
                try {
                    runBlocking {
                        BiliLogin.login { st ->
                            when (st) {
                                is BiliLoginState.QrReady -> { qrUrl = st.qrUrl; phase = "qr" }
                                BiliLoginState.WaitingScan -> if (qrUrl != null) phase = "wait"
                                BiliLoginState.ScannedConfirm -> phase = "confirm"
                                BiliLoginState.Success -> { phase = "ok"; qrUrl = null }
                                BiliLoginState.Expired -> { phase = "expired"; qrUrl = null }
                                is BiliLoginState.Failed -> { phase = "failed"; qrUrl = null }
                                else -> {}
                            }
                        }
                    }
                } catch (e: Exception) {
                    app.orchard.tv.system.DiagLog.e("手机页 B 站登录失败", e)
                    phase = "failed"
                } finally {
                    running = false
                }
            }.start()
        }
    }

    companion object {
        const val PORT = 8790
const val HTTPS_PORT = 8791
        private const val TAG = "AerialPhone"
        /** Enough for a batch of phone photos at full size. */
        private const val MAX_UPLOAD = 200L * 1024 * 1024
        /** A backup carries photos and films, so it gets its own, much higher ceiling. */
        private const val MAX_BACKUP = 4L * 1024 * 1024 * 1024
        /** As for an input's name: Home's caption has room for about this much. */
        private const val FOLDER_NAME_MAX = 24

        @Volatile
        private var running: PhoneServer? = null
        @Volatile
        private var secureRunning: PhoneServer? = null

        /**
         * Listens for as long as Aerial runs, from Home's start (MainActivity.startWork), so a
         * computer can open the page at any time without Personalize open on the TV. On every
         * interface: the address the TV has may change, the page stays the same.
         */
        @Synchronized
        private fun keystoreFile(context: Context): File = File(context.filesDir, "aerial.p12").also { f ->
            if (!f.exists()) context.assets.open("aerial.p12").use { input ->
                FileOutputStream(f).use { output -> input.copyTo(output) }
            }
        }

        fun listen(context: Context): PhoneServer? {
            running?.let { if (it.isAlive) return it }
            val appCtx = context.applicationContext
            val tok = token(context)
            // HTTP on 8790 (WeChat/browser)
            val http = runCatching {
                PhoneServer(appCtx, tok).also {
                    it.start(SOCKET_READ_TIMEOUT, true)
                    running = it
                }
            }.onFailure { Log.w(TAG, "HTTP listen failed", it) }.getOrNull() ?: return null
            // HTTPS on 8791 (GPS/app)
            runCatching {
                PhoneServer(appCtx, tok, HTTPS_PORT).also { server ->
                    val ks = KeyStore.getInstance("PKCS12")
                    appCtx.assets.open("aerial.p12").use { ks.load(it, "aerial123".toCharArray()) }
                    val kmf = javax.net.ssl.KeyManagerFactory.getInstance(javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm())
                    kmf.init(ks, "aerial123".toCharArray())
                    val ctx = javax.net.ssl.SSLContext.getInstance("TLS")
                    ctx.init(kmf.keyManagers, null, java.security.SecureRandom())
                    server.makeSecure(ctx.serverSocketFactory, null)
                    server.isSecure = true
                    server.start(SOCKET_READ_TIMEOUT, true)
                    secureRunning = server
                }
            }.onFailure { Log.w(TAG, "HTTPS listen failed", it) }
            return http
        }

        /** The address to put in the QR code, listening first if need be, or null offline. */
        fun start(context: Context): String? {
            val ip = lanAddress(context) ?: return null
            val server = listen(context) ?: return null
            // 地址带上本版 versionCode: 升级后二维码里的地址就变了, 手机那头不会命中旧文档缓存。
            return "http://$ip:$PORT/v${app.orchard.tv.BuildConfig.VERSION_CODE}/"
        }

        /**
         * Kept from one start to the next, so the address can be bookmarked on a computer and the
         * phone's tab still works the next day.
         */
        private fun token(context: Context): String {
            val prefs = context.getSharedPreferences("phone_page", Context.MODE_PRIVATE)
            prefs.getString("token", null)?.takeIf { it.length == 8 }?.let { return it }
            return newToken().also { prefs.edit().putString("token", it).apply() }
        }

        private fun newToken(): String {
            val alphabet = "abcdefghjkmnpqrstuvwxyz23456789"
            val rnd = SecureRandom()
            return (1..8).map { alphabet[rnd.nextInt(alphabet.length)] }.joinToString("")
        }

        fun lanAddress(context: Context): String? {
            val cm = context.getSystemService<ConnectivityManager>() ?: return null
            val current = cm.currentNetwork()
            // Under a proxy app's VPN the default network is the tunnel, whose address the phone
            // cannot reach (Clash and the like use 198.18.0.1; Xiaomi S55, issue #667). The Wi-Fi
            // or Ethernet network under it is still in allNetworks: take its address first.
            val networks = runCatching { cm.allNetworks.toList() }.getOrDefault(emptyList())
            val lan = networks.filter { n ->
                val caps = runCatching { cm.getNetworkCapabilities(n) }.getOrNull() ?: return@filter false
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
            }.sortedByDescending { it == current }
            return (lan + listOfNotNull(current)).firstNotNullOfOrNull { n ->
                runCatching { cm.getLinkProperties(n) }.getOrNull()?.linkAddresses?.map { it.address }
                    ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress && !it.isLinkLocalAddress && !isBenchmark(it) }
            }?.hostAddress
        }

        /** 198.18.0.0/15, the range proxy apps put their tunnel in; never a home network. */
        private fun isBenchmark(address: java.net.InetAddress): Boolean {
            val b = address.address
            return b.size == 4 && (b[0].toInt() and 0xff) == 198 && (b[1].toInt() and 0xfe) == 18
        }

        /** A QR code, dark modules on white, each module [scale] pixels square. */
        fun qr(text: String, scale: Int = 8): Bitmap {
            val matrix = QRCodeWriter().encode(
                text, BarcodeFormat.QR_CODE, 0, 0,
                mapOf(EncodeHintType.MARGIN to 0, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M),
            )
            val n = matrix.width
            val bmp = createBitmap(n * scale, n * scale)
            for (y in 0 until n) for (x in 0 until n) {
                if (matrix[x, y]) for (dy in 0 until scale) for (dx in 0 until scale) bmp.setPixel(x * scale + dx, y * scale + dy, Color.BLACK)
                else for (dy in 0 until scale) for (dx in 0 until scale) bmp.setPixel(x * scale + dx, y * scale + dy, Color.WHITE)
            }
            return bmp
        }
    }
}
