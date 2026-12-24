package app.orchard.tv.ui.home

import android.view.KeyEvent as NativeKeyEvent
import android.content.Context
import android.view.inputmethod.InputMethodManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.orchard.tv.apps.BiliAccount
import app.orchard.tv.apps.danmaku.DanmakuApi
import app.orchard.tv.apps.danmaku.SendResult
import app.orchard.tv.ui.components.Pressable
import app.orchard.tv.ui.components.consumeTaps
import app.orchard.tv.ui.components.dismissOnTap
import app.orchard.tv.ui.components.liquidGlass
import app.orchard.tv.system.DiagLog
import app.orchard.tv.ui.theme.Motion
import app.orchard.tv.ui.theme.Palette
import app.orchard.tv.ui.theme.Type
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * TV 端发弹幕弹窗: 输入框聚焦后拉起系统原有输入法(IME), 发送走原生代理 [DanmakuApi.send]。
 * 未登录不显示输入框, 只给提示; 发送成功关闭, 失败在面板内提示原因。
 */
@Composable
fun DanmakuSendDialog(
    visible: Boolean,
    roomId: Long?,
    onDismiss: () -> Unit,
) {
    // 用 TextFieldValue 保留光标选区: 遥控器左右键需要手动移动光标, 纯字符串拿不到 selection。
    var field by remember { mutableStateOf(TextFieldValue("")) }
    var sending by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var inputFocused by remember { mutableStateOf(false) }
    // 是否允许拉起输入法: 开窗/按确认键置真; 离开输入框到按钮后回焦不自动弹, 等用户按 OK/回车。
    // Compose 文本框重新获焦会由系统默认拉起 IME, 程序化回焦那一帧必须压掉, 否则未按键也会弹。
    var imeAllowed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val loggedIn = BiliAccount.loggedIn
    val focusRequester = remember { FocusRequester() }
    val cancelReq = remember { FocusRequester() }
    val sendReq = remember { FocusRequester() }
    val rootFocus = remember { FocusRequester() }
    // 当前持焦节点: 0 输入框 / 1 取消 / 2 发送。预览层按它手动转交, 不依赖焦点邻居链接。
    var focusTarget by remember { mutableStateOf(0) }
    val keyboard = LocalSoftwareKeyboardController.current
    val view = LocalView.current
    // Compose 键盘控制器之外再走系统 IMM 兜底: 部分 TV 固件 keyboard.show() 不通, 直接对当前
    // 聚焦 View 调 showSoftInput 拉起系统输入法; 两者都调, 互不干扰。目标用 findFocus() —— 宿主根
    // View 通常不聚焦, 对它 showSoftInput 会被系统拒掉。
    val showIme: () -> Unit = {
        keyboard?.show()
        runCatching {
            val imm = view.context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            val target = view.findFocus() ?: view
            view.post {
                val ok = imm.showSoftInput(target, InputMethodManager.SHOW_IMPLICIT)
                DiagLog.i("弹幕弹窗 showSoftInput: target=${target.javaClass.simpleName} ok=$ok")
            }
        }.onFailure { DiagLog.i("弹幕弹窗 IMM 兜底异常: ${it.message}") }
    }
    // 遥控器左右键手动移动光标: TV IME 不把方向键喂给文本框, 默认走焦点搜索。dir=-1 左 / +1 右。
    // 根预览层与输入框 onKeyEvent 两路都调它, 保证按键能移动光标(部分固件输入框节点收不到键)。
    val moveCursor: (Int) -> Unit = { dir ->
        val pos = (field.selection.end + dir).coerceIn(0, field.text.length)
        field = field.copy(selection = TextRange(pos))
        DiagLog.i("弹幕弹窗光标${if (dir < 0) "左" else "右"}移: 段=${field.selection.start}-${field.selection.end} 长度=${field.text.length}")
    }
    val dismiss: () -> Unit = { keyboard?.hide(); onDismiss() }
    BackHandler(enabled = visible, onBack = dismiss)

    LaunchedEffect(visible) {
        if (visible) {
            // 每次开窗重置内容/错误/发送态, 避免上次发送留下的文字残留。
            field = TextFieldValue("")
            error = null
            sending = false
            // 根节点先接住焦点, 抢在上层胶囊/背景卡重搜之前; 不等帧, 避免两帧空档被候选抢走。
            runCatching { rootFocus.requestFocus() }
            withFrameNanos { }
            runCatching { focusRequester.requestFocus() }
            // 开窗直接拉起输入法: 焦点落到输入框后 show(); 之后若离开输入框再回来, 按确认键再次调起。
            imeAllowed = true
            showIme()
        }
    }

    // 失败胶囊停留约 2.2 秒后自动消失, 避免常驻红字压住弹窗。
    LaunchedEffect(error) {
        if (error != null) { delay(2200); error = null }
    }

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(200, easing = Motion.EaseOut)) + scaleIn(tween(300, easing = Motion.Drawer), initialScale = 0.94f),
        exit = fadeOut(tween(150, easing = Motion.EaseOut)) + scaleOut(tween(150, easing = Motion.EaseOut), targetScale = 0.97f),
        modifier = Modifier.fillMaxSize(),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .dismissOnTap(dismiss)
                .background(Color.Black.copy(alpha = 0.45f))
                .focusRequester(rootFocus)
                .focusable(true)
                // 预览层按当前持焦节点手动转交方向键: 输入框/输入法可能吞键, 焦点邻居链接在本弹窗
                // 不可靠, 不等到子节点再处理。DOWN 恒到取消; RIGHT 取消→发送; LEFT 发送→取消;
                // UP 取消/发送→输入框, 预览层先抢(按钮自身 onKey 仅兜底), 避免部分机型按钮键值不稳回不来。
                .onPreviewKeyEvent { e ->
                    if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when (e.nativeKeyEvent.keyCode) {
                        NativeKeyEvent.KEYCODE_DPAD_DOWN -> {
                            runCatching { cancelReq.requestFocus() }; true
                        }
                        NativeKeyEvent.KEYCODE_DPAD_UP -> {
                            // 先记录 UP 是否到达弹窗: 区分"键被 IME/系统吞掉"和"到达了但转移失败"。
                            DiagLog.i("弹幕弹窗 根预览 UP: focusTarget=$focusTarget")
                            if (focusTarget == 1 || focusTarget == 2) {
                                // 同帧 requestFocus 与按钮 onKey 竞争易被当前焦点态覆盖; 下一帧再请求,
                                // 避免同步转移在当前键帧被回滚。
                                scope.launch {
                                    withFrameNanos { }
                                    runCatching { focusRequester.requestFocus() }
                                        .onFailure { DiagLog.i("弹幕弹窗 UP 回焦异常: ${it.message}") }
                                }
                                true
                            } else false
                        }
                        NativeKeyEvent.KEYCODE_DPAD_RIGHT -> {
                            when {
                                focusTarget == 0 -> { moveCursor(1); true }
                                focusTarget == 1 -> { runCatching { sendReq.requestFocus() }; true }
                                else -> false
                            }
                        }
                        NativeKeyEvent.KEYCODE_DPAD_LEFT -> {
                            when {
                                focusTarget == 0 -> { moveCursor(-1); true }
                                focusTarget == 2 -> { runCatching { cancelReq.requestFocus() }; true }
                                else -> false
                            }
                        }
                        // 输入框持焦时按确认键调起系统输入法: 根预览兜底, 不依赖输入框节点收到键。
                        NativeKeyEvent.KEYCODE_DPAD_CENTER,
                        NativeKeyEvent.KEYCODE_ENTER,
                        NativeKeyEvent.KEYCODE_NUMPAD_ENTER -> {
                            if (focusTarget == 0) {
                                imeAllowed = true
                                DiagLog.i("弹幕弹窗 根预览 OK 调起 IME: keyboard=${keyboard != null}")
                                showIme(); true
                            } else false
                        }
                        else -> false
                    }
                }
                // 浮层内 BACK 第一下就关窗, 不依赖 BackHandler 回调栈, 避免被输入框/输入法抢先吃掉。
                .onKeyEvent { e ->
                    if (e.nativeKeyEvent.keyCode == NativeKeyEvent.KEYCODE_BACK && e.type == KeyEventType.KeyDown) {
                        dismiss(); true
                    } else false
                }
                // 根可聚焦但四向 Cancel: 打开瞬间先由根接住焦点, 再转交输入框; 边界外不逃逸到上层。
                .focusProperties {
                    up = FocusRequester.Cancel
                    down = FocusRequester.Cancel
                    left = FocusRequester.Cancel
                    right = FocusRequester.Cancel
                },
            contentAlignment = Alignment.Center,
        ) {
            Column(
                Modifier
                    .consumeTaps()
                    .liquidGlass(28.dp)
                    .padding(horizontal = 36.dp, vertical = 28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                androidx.compose.foundation.text.BasicText("发送弹幕", style = Type.Title)
                Spacer(Modifier.height(10.dp))
                if (!loggedIn) {
                    androidx.compose.foundation.text.BasicText(
                        "登录 B 站后才能发送弹幕",
                        style = Type.Caption.copy(color = Palette.SecondaryLabel),
                    )
                    Spacer(Modifier.height(18.dp))
                    Pressable(onClick = dismiss, focusRequester = focusRequester) { state ->
                        val bg = if (state.focused) Palette.Focus else Palette.Fill
                        val fg = if (state.focused) Palette.OnFocus else Palette.Label
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(14.dp))
                                .background(bg)
                                .border(1.dp, Palette.Hairline, RoundedCornerShape(14.dp))
                                .padding(horizontal = 20.dp, vertical = 10.dp),
                        ) {
                            androidx.compose.foundation.text.BasicText("关闭", style = Type.Headline.copy(color = fg))
                        }
                    }
                    return@Column
                }

                // 失败胶囊: 深灰底圆角提示, 出现约 2.2 秒后由 LaunchedEffect(error) 自动清空消失。
                AnimatedVisibility(visible = error != null) {
                    Box(
                        Modifier.padding(top = 10.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(16.dp))
                                .background(Palette.FillStronger)
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                        ) {
                            androidx.compose.foundation.text.BasicText(
                                error ?: "",
                                style = Type.Caption.copy(color = Palette.Label),
                            )
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                BasicTextField(
                    value = field,
                    onValueChange = { v ->
                        // 30 字上限: 超长时截断到 30, 光标贴到末尾。
                        if (v.text.length <= 30) field = v
                        else field = field.copy(text = field.text.take(30), selection = TextRange(30))
                    },
                    modifier = Modifier
                        .focusRequester(focusRequester)
                        .onFocusChanged {
                            inputFocused = it.isFocused
                            if (it.isFocused) {
                                focusTarget = 0
                                // 程序化回焦(从按钮 UP 回来)未按确认键: 压掉系统默认拉起的 IME。
                                if (!imeAllowed) keyboard?.hide()
                            } else {
                                // 离开字段: 下次回焦不自动弹, 必须再按 OK/回车才调起。
                                imeAllowed = false
                            }
                            DiagLog.i("弹幕弹窗输入框聚焦: focused=${it.isFocused}")
                        }
                        .focusProperties { down = cancelReq; up = FocusRequester.Cancel }
                        .onKeyEvent { e ->
                            if (e.type != KeyEventType.KeyDown) return@onKeyEvent false
                            when (e.nativeKeyEvent.keyCode) {
                                NativeKeyEvent.KEYCODE_DPAD_DOWN -> {
                                    runCatching { cancelReq.requestFocus() }; true
                                }
                                // 遥控器左右键手动移动光标: 电视 IME 不把方向键喂给文本框, 默认走焦点搜索。
                                NativeKeyEvent.KEYCODE_DPAD_LEFT -> { moveCursor(-1); true }
                                NativeKeyEvent.KEYCODE_DPAD_RIGHT -> { moveCursor(1); true }
                                // 开窗已直接拉起 IME; 离开输入框再回来时按确认键(OK/回车)再次调起。
                                NativeKeyEvent.KEYCODE_DPAD_CENTER,
                                NativeKeyEvent.KEYCODE_ENTER,
                                NativeKeyEvent.KEYCODE_NUMPAD_ENTER -> {
                                    DiagLog.i("弹幕弹窗 OK 调起 IME: keyboard=${keyboard != null}")
                                    imeAllowed = true
                                    showIme(); true
                                }
                                else -> false
                            }
                        }
                        .widthIn(min = 260.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Palette.Fill)
                        .border(1.dp, if (inputFocused) Palette.Focus else Palette.Hairline, RoundedCornerShape(12.dp))
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    textStyle = TextStyle(color = Palette.Label, fontSize = 17.sp, fontWeight = FontWeight.Medium),
                    cursorBrush = SolidColor(Color.White),
                    singleLine = true,
                )
                Spacer(Modifier.height(18.dp))
                Row(horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(12.dp)) {
                    Pressable(
                        onClick = dismiss,
                        focusRequester = cancelReq,
                        onFocusState = { f -> if (f) focusTarget = 1; DiagLog.i("弹幕弹窗按钮聚焦: 取消 focused=$f") },
                        modifier = Modifier.focusProperties { right = sendReq; up = focusRequester },
                        onKey = { e ->
                            if (e.type == KeyEventType.KeyDown && e.nativeKeyEvent.keyCode == NativeKeyEvent.KEYCODE_DPAD_UP) {
                                scope.launch { withFrameNanos { }; runCatching { focusRequester.requestFocus() } }
                                true
                            } else false
                        },
                    ) { state ->
                        val bg = if (state.focused) Palette.Focus else Palette.Fill
                        val fg = if (state.focused) Palette.OnFocus else Palette.Label
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(14.dp))
                                .background(bg)
                                .border(1.dp, Palette.Hairline, RoundedCornerShape(14.dp))
                                .padding(horizontal = 20.dp, vertical = 10.dp),
                        ) {
                            androidx.compose.foundation.text.BasicText("取消", style = Type.Headline.copy(color = fg))
                        }
                    }
                    Pressable(
                        onClick = {
                            val msg = field.text.trim()
                            if (msg.isNotEmpty() && roomId != null && !sending) {
                                sending = true; error = null
                                scope.launch {
                                    // send 是同步联网: 必须切 IO, 否则主线程抛 NetworkOnMainThreadException(消息为 null)。
                                    val r = withContext(Dispatchers.IO) { DanmakuApi.send(roomId, msg) }
                                    withContext(Dispatchers.Main) {
                                        sending = false
                                        when (r) {
                                            // 发送成功清空输入框再关窗, 下次开窗不残留上次内容。
                                            is SendResult.Success -> { field = TextFieldValue(""); error = null; dismiss() }
                                            is SendResult.NotLoggedIn -> error = "请先登录 B 站账号"
                                            is SendResult.Failure -> error = dmFailText(r.code, r.message)
                                        }
                                    }
                                }
                            } else if (msg.isEmpty()) {
                                error = "请输入弹幕内容"
                            } else if (roomId == null) {
                                error = "当前直播间未解析到房间号"
                            }
                        },
                        enabled = !sending,
                        focusRequester = sendReq,
                        onFocusState = { f -> if (f) focusTarget = 2; DiagLog.i("弹幕弹窗按钮聚焦: 发送 focused=$f") },
                        modifier = Modifier.focusProperties { left = cancelReq; up = focusRequester },
                        onKey = { e ->
                            if (e.type == KeyEventType.KeyDown && e.nativeKeyEvent.keyCode == NativeKeyEvent.KEYCODE_DPAD_UP) {
                                scope.launch { withFrameNanos { }; runCatching { focusRequester.requestFocus() } }
                                true
                            } else false
                        },
                    ) { state ->
                        val bg = if (state.focused) Palette.Focus else Palette.Fill
                        val fg = if (state.focused) Palette.OnFocus else Palette.Label
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(14.dp))
                                .background(bg)
                                .border(1.dp, Palette.Hairline, RoundedCornerShape(14.dp))
                                .padding(horizontal = 20.dp, vertical = 10.dp),
                        ) {
                            androidx.compose.foundation.text.BasicText(
                                if (sending) "发送中…" else "发送",
                                style = Type.Headline.copy(color = fg),
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 发送失败文案统一口径(与手机端 H5 对齐): code=-1 归网络错误; 其余优先 B 站 message, 空则"发送失败", 并附错误码。 */
private fun dmFailText(code: Int, msg: String): String {
    if (code == -1) return "网络错误，请稍后重试"
    val base = msg.ifBlank { "发送失败" }
    return if (code != 0) "$base($code)" else base
}
