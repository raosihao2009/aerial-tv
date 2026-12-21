package app.orchard.tv.ui.home

import android.view.KeyEvent as NativeKeyEvent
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
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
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
    var text by remember { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val loggedIn = BiliAccount.loggedIn
    val focusRequester = remember { FocusRequester() }
    val cancelReq = remember { FocusRequester() }
    val sendReq = remember { FocusRequester() }
    val rootFocus = remember { FocusRequester() }
    // 当前持焦节点: 0 输入框 / 1 取消 / 2 发送。预览层按它手动转交, 不依赖焦点邻居链接。
    var focusTarget by remember { mutableStateOf(0) }
    val keyboard = LocalSoftwareKeyboardController.current
    val dismiss: () -> Unit = { keyboard?.hide(); onDismiss() }
    BackHandler(enabled = visible, onBack = dismiss)

    LaunchedEffect(visible) {
        if (visible) {
            // 根节点先接住焦点, 抢在上层胶囊/背景卡重搜之前; 不等帧, 避免两帧空档被候选抢走。
            runCatching { rootFocus.requestFocus() }
            withFrameNanos { }
            runCatching { focusRequester.requestFocus() }
            keyboard?.show()
        }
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
                // 不可靠, 不等到子节点再处理。DOWN 恒到取消; RIGHT 取消→发送; LEFT 发送→取消; UP 按钮→输入框。
                .onPreviewKeyEvent { e ->
                    if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when (e.nativeKeyEvent.keyCode) {
                        NativeKeyEvent.KEYCODE_DPAD_DOWN -> {
                            runCatching { cancelReq.requestFocus() }; true
                        }
                        NativeKeyEvent.KEYCODE_DPAD_RIGHT -> {
                            if (focusTarget == 1) { runCatching { sendReq.requestFocus() }; true } else false
                        }
                        NativeKeyEvent.KEYCODE_DPAD_LEFT -> {
                            if (focusTarget == 2) { runCatching { cancelReq.requestFocus() }; true } else false
                        }
                        NativeKeyEvent.KEYCODE_DPAD_UP -> {
                            if (focusTarget == 1 || focusTarget == 2) { runCatching { focusRequester.requestFocus() }; true } else false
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

                val fieldError = error
                if (fieldError != null) {
                    androidx.compose.foundation.text.BasicText(
                        fieldError,
                        style = Type.Caption.copy(color = Palette.Red),
                    )
                    Spacer(Modifier.height(8.dp))
                }
                BasicTextField(
                    value = text,
                    onValueChange = { if (it.length <= 30) text = it },
                    modifier = Modifier
                        .focusRequester(focusRequester)
                        .onFocusChanged {
                            if (it.isFocused) focusTarget = 0
                            DiagLog.i("弹幕弹窗输入框聚焦: focused=${it.isFocused}")
                        }
                        .focusProperties { down = cancelReq }
                        // 显式兜底: BasicTextField 有时不认方向邻居链接, 按下直接把焦点交给取消按钮。
                        .onKeyEvent { e ->
                            if (e.type == KeyEventType.KeyDown && e.nativeKeyEvent.keyCode == NativeKeyEvent.KEYCODE_DPAD_DOWN) {
                                runCatching { cancelReq.requestFocus() }; true
                            } else false
                        }
                        .widthIn(min = 260.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Palette.Fill)
                        .border(1.dp, Palette.Hairline, RoundedCornerShape(12.dp))
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    textStyle = TextStyle(color = Palette.Label, fontSize = 17.sp, fontWeight = FontWeight.Medium),
                    singleLine = true,
                )
                Spacer(Modifier.height(18.dp))
                Row(horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(12.dp)) {
                    Pressable(
                        onClick = dismiss,
                        focusRequester = cancelReq,
                        onFocusState = { f -> if (f) focusTarget = 1; DiagLog.i("弹幕弹窗按钮聚焦: 取消 focused=$f") },
                        modifier = Modifier.focusProperties { right = sendReq; up = focusRequester },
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
                            val msg = text.trim()
                            if (msg.isNotEmpty() && roomId != null && !sending) {
                                sending = true; error = null
                                scope.launch {
                                    // send 是同步联网: 必须切 IO, 否则主线程抛 NetworkOnMainThreadException(消息为 null)。
                                    val r = withContext(Dispatchers.IO) { DanmakuApi.send(roomId, msg) }
                                    withContext(Dispatchers.Main) {
                                        sending = false
                                        when (r) {
                                            is SendResult.Success -> dismiss()
                                            is SendResult.NotLoggedIn -> error = "未登录，请重新登录"
                                            is SendResult.Failure -> error = r.message.ifEmpty { "发送失败" }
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
