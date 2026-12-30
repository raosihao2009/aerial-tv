package app.orchard.tv.ui.home

import android.view.KeyEvent as NativeKeyEvent
import android.content.Context
import android.view.inputmethod.InputMethodManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.IntOffset
import app.orchard.tv.apps.BiliAccount
import app.orchard.tv.apps.danmaku.DanmakuApi
import app.orchard.tv.apps.danmaku.Emote
import app.orchard.tv.apps.danmaku.SendResult
import app.orchard.tv.ui.components.Pressable
import app.orchard.tv.ui.components.smoothBackground
import app.orchard.tv.ui.components.consumeTaps
import app.orchard.tv.ui.components.dismissOnTap
import app.orchard.tv.ui.components.liquidGlass
import app.orchard.tv.system.DiagLog
import app.orchard.tv.ui.theme.Motion
import app.orchard.tv.ui.theme.Palette
import app.orchard.tv.ui.theme.Glyph
import app.orchard.tv.ui.theme.GlyphIcon
import app.orchard.tv.ui.theme.Type
import android.graphics.BitmapFactory
import java.net.HttpURLConnection
import java.net.URL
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
    /** 全局底部磨砂提示(和直播切换同款 GlassToast): 失败/前置校验原因由上层在屏底滑出展示。 */
    onToast: (String) -> Unit = {},
) {
    // 用 TextFieldValue 保留光标选区: 遥控器左右键需要手动移动光标, 纯字符串拿不到 selection。
    var field by remember { mutableStateOf(TextFieldValue("")) }
    var sending by remember { mutableStateOf(false) }
    var inputFocused by remember { mutableStateOf(false) }
    // 是否允许拉起输入法: 开窗/按确认键置真; 离开输入框到按钮后回焦不自动弹, 等用户按 OK/回车。
    // Compose 文本框重新获焦会由系统默认拉起 IME, 程序化回焦那一帧必须压掉, 否则未按键也会弹。
    var imeAllowed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val localDensity = LocalDensity.current
    val density = localDensity.density
    // 输入框按一行 20 个全角汉字给宽: 单字 17.sp 转 dp ×20 + 输入框水平内边距 28 + 弹窗水平内边距 72; 屏宽做上限, 两边各留 32dp。
    val charWdp = with(localDensity) { 17.sp.toDp() }
    val dialogWdp = (20 * charWdp.value + 28 + 72).toInt()
        .coerceAtMost(LocalConfiguration.current.screenWidthDp - 64)
    // 输入框文本横滑状态: 超长单行手动左右滚动, 不换行; 可见层与透明层共用同一 state 同步。
    val textScroll = rememberScrollState()
    val loggedIn = BiliAccount.loggedIn
    val focusRequester = remember { FocusRequester() }
    val cancelReq = remember { FocusRequester() }
    val sendReq = remember { FocusRequester() }
    val rootFocus = remember { FocusRequester() }
    // 当前持焦节点: 0 输入框 / 1 取消 / 2 发送 / 4 表情格 / 5 分类切换钮。预览层按它手动转交, 不依赖焦点邻居链接。
    var focusTarget by remember { mutableStateOf(0) }
    // 全量表情(三类); 当前分类下展示的表情; 焦点请求表与当前列一一对应。
    var emotes by remember { mutableStateOf<List<Emote>>(emptyList()) }
    var orderedEmotes by remember { mutableStateOf<List<Emote>>(emptyList()) }
    var activeCategory by remember { mutableStateOf("system") }
    var emoteFocusIndex by remember { mutableStateOf(-1) }
    val emoteReqs = remember { mutableStateListOf<FocusRequester>() }
    // 表情排最右的分类切换钮: 循环 system→official→room→system。
    val switchReq = remember { FocusRequester() }
    // 表情横滑状态: 贴边判断驱动左右渐隐遮罩(贴边侧不遮, 首末格完整显示)。
    val emoteScroll = rememberScrollState()
    // 三类顺序与展示名, 供切换钮循环与文案。
    val emoteCategories = listOf("system" to "黄脸表情", "official" to "通用表情", "room" to "房间表情")
    // 输入框内混排的系统小表情: 顺序对应 field.text 中占位符 \uFFFC 出现次序; 上层 BasicText 按此渲位图。
    val inlineEmotes = remember { mutableStateListOf<Emote>() }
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

    // 输入框内嵌表情占位符: 透明文字层占一个字符, 上层 BasicText 替换成表情位图。
    val emotePlaceholder = '\uFFFC'
    // 序列化: 普通字符保留, 占位符按序回填表情触发词, 得到待发送文本。
    val serializeText: () -> String = {
        val sb = StringBuilder()
        var ei = 0
        field.text.forEach { ch ->
            if (ch == emotePlaceholder) {
                sb.append(inlineEmotes.getOrNull(ei)?.label ?: "")
                ei++
            } else sb.append(ch)
        }
        sb.toString()
    }
    // 系统小表情插入光标处成内嵌位图; 通用/房间大表情仍直发, 不走这里。
    fun insertEmote(emote: Emote) {
        if (emote.label.isEmpty()) return
        if (danmakuWeight(serializeText()) + weightOfString(emote.label) > DM_MAX_CHARS) { onToast("弹幕内容过长"); return }
        val sel = field.selection
        val before = field.text.substring(0, sel.start)
        val slotIndex = before.count { it == emotePlaceholder }
        val next = before + emotePlaceholder + field.text.substring(sel.end)
        inlineEmotes.add(slotIndex, emote)
        val pos = (sel.start + 1).coerceAtMost(next.length)
        field = field.copy(text = next, selection = TextRange(pos))
    }
    // 统一发送: 普通文字/系统混排 dmType=0; 通用/房间大表情直发 dmType=1(表情包弹幕)。
    // 成功清空输入框再关窗, 失败走底部磨砂提示。
    val sendMsg: (String, Int) -> Unit = { raw, dmType ->
        val msg = raw.trim()
        if (msg.isNotEmpty() && roomId != null && !sending) {
            sending = true
            scope.launch {
                val r = withContext(Dispatchers.IO) { DanmakuApi.send(roomId, msg, dmType = dmType) }
                withContext(Dispatchers.Main) {
                    sending = false
                    when (r) {
                        is SendResult.Success -> { field = TextFieldValue(""); inlineEmotes.clear(); dismiss() }
                        is SendResult.NotLoggedIn -> onToast("请先登录 B 站账号")
                        is SendResult.Failure -> onToast(dmFailText(r.code, r.message))
                    }
                }
            }
        }
    }

    // 按当前分类重建展示列与焦点请求表。
    fun rebuildOrdered() {
        orderedEmotes = emotes.filter { it.category == activeCategory }
        emoteReqs.clear()
        emoteReqs.addAll(orderedEmotes.map { FocusRequester() })
    }
    LaunchedEffect(visible, roomId) {
        if (!visible || roomId == null) return@LaunchedEffect
        val list = withContext(Dispatchers.IO) { DanmakuApi.emoticons(roomId) }
        emotes = list
        if (list.none { it.category == activeCategory }) {
            activeCategory = emoteCategories.firstOrNull { (g, _) -> list.any { it.category == g } }?.first ?: "system"
        }
        rebuildOrdered()
        DiagLog.i("弹幕弹窗表情列表: 数量=${list.size} 当前=$activeCategory")
    }
    // 切换分类时按新分类重建展示列。
    LaunchedEffect(activeCategory) { rebuildOrdered() }
    // 循环到下一个有表情的分类; 跳过后清空表情格选中位。找到即停, 不被后续分类覆盖。
    fun categoryLabel(c: String) = when (c) {
        "system" -> "黄脸表情"; "official" -> "通用表情"; "room" -> "房间表情"; else -> c
    }
    // 回到表情排时定位到上次选中的格; 未选/越界兜底首格, 再兜底切换钮。
    fun emoteFocusReq(): FocusRequester =
        emoteReqs.getOrNull(emoteFocusIndex) ?: emoteReqs.firstOrNull() ?: switchReq
    fun switchCategory() {
        val keys = emoteCategories.map { it.first }
        var i = keys.indexOf(activeCategory)
        repeat(keys.size) {
            i = (i + 1) % keys.size
            if (emotes.any { it.category == keys[i] }) {
                activeCategory = keys[i]; emoteFocusIndex = -1
                DiagLog.i("弹幕弹窗切换分类: ->$activeCategory 数量=${orderedEmotes.size}")
                return
            }
        }
    }

    LaunchedEffect(visible) {
        if (visible) {
            // 每次开窗重置内容/发送态, 避免上次发送留下的文字残留。
            field = TextFieldValue("")
            inlineEmotes.clear()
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

    // 切换分类后表情排回到开头, 避免上一分类滚到中段、新分类首格被挡。
    LaunchedEffect(activeCategory) {
        emoteScroll.scrollTo(0)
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
                            // 输入框 DOWN 进第一个表情格(常驻排); 表情排(4/5) DOWN 落发送键; 按钮行 DOWN 为边界不动。
                            when (focusTarget) {
                                0 -> if (orderedEmotes.isNotEmpty()) runCatching { emoteFocusReq().requestFocus() }
                                4, 5 -> runCatching { sendReq.requestFocus() }
                                else -> {}
                            }
                            true
                        }
                        NativeKeyEvent.KEYCODE_DPAD_UP -> {
                            // 纵向链: 输入框(0) ↑ 表情排(4/5) ↑ 按钮(1/2)。
                            // 按钮 UP 先回表情排首格(不跳过表情直达输入框); 表情排 UP 才回输入框。
                            DiagLog.i("弹幕弹窗 根预览 UP: focusTarget=$focusTarget")
                            when (focusTarget) {
                                1, 2 -> scope.launch {
                                    withFrameNanos { }
                                    runCatching { emoteFocusReq().requestFocus() }
                                        .onFailure { DiagLog.i("弹幕弹窗 UP 回表情排异常: ${it.message}") }
                                }
                                4, 5 -> scope.launch {
                                    withFrameNanos { }
                                    runCatching { focusRequester.requestFocus() }
                                        .onFailure { DiagLog.i("弹幕弹窗 UP 回焦异常: ${it.message}") }
                                }
                                else -> {}
                            }
                            true
                        }
                        NativeKeyEvent.KEYCODE_DPAD_RIGHT -> {
                            when {
                                focusTarget == 4 -> {
                                    // 末格 RIGHT 为右边界不动; 否则下一格。同帧 requestFocus 易被滚动容器回滚, 下一帧再请求。
                                    if (emoteFocusIndex < orderedEmotes.lastIndex) {
                                        val n = emoteFocusIndex + 1
                                        runCatching { emoteReqs.getOrNull(n)?.requestFocus() }
                                    }
                                    true
                                }
                                focusTarget == 5 -> {
                                    // 切换钮在排最左, RIGHT 回到上次选中的格。
                                    runCatching { emoteFocusReq().requestFocus() }; true
                                }
                                focusTarget == 0 -> { moveCursor(1); true }
                                focusTarget == 1 -> { runCatching { sendReq.requestFocus() }; true }
                                else -> false
                            }
                        }
                        NativeKeyEvent.KEYCODE_DPAD_LEFT -> {
                            when {
                                focusTarget == 4 -> {
                                    // 首格 LEFT 回最左切换钮; 否则上一格。
                                    if (emoteFocusIndex > 0) {
                                        val p = emoteFocusIndex - 1
                                        runCatching { emoteReqs.getOrNull(p)?.requestFocus() }
                                    } else runCatching { switchReq.requestFocus() }
                                    true
                                }
                                focusTarget == 5 -> {
                                    // 切换钮在排最左, LEFT 为横向边界: 守在钮上, 不回输入框。
                                    true
                                }
                                focusTarget == 0 -> {
                                    // 输入框 LEFT 只移光标, 不横向跳进表情排(进表情走纵向 DOWN)。
                                    moveCursor(-1); true
                                }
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
                    // 宽度约束放最前: 按一行 40 个黄脸所需宽夹紧, 避免内部 fillMaxWidth 行在 loose 约束下把列顶宽; widthIn(max) 双保险。
                    .width(dialogWdp.dp)
                    .widthIn(max = dialogWdp.dp)
                    .consumeTaps()
                    .liquidGlass(28.dp)
                    .onGloballyPositioned { c ->
                        DiagLog.i("弹幕弹窗 外框=${c.size.width}px dp=${(c.size.width / density).toInt()} density=$density")
                    }
                    .padding(horizontal = 36.dp, vertical = 28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp),
                ) {
                    GlyphIcon(Glyph.DanmuSend, Palette.Label, 20.dp)
                    androidx.compose.foundation.text.BasicText("发送弹幕", style = Type.Title)
                }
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

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                Box(
                        Modifier.weight(1f)
                            .widthIn(min = 260.dp)
                            // 锁固定高: 内嵌表情位图高(22dp)略高于文字行高, 不锁高会在加表情后把框轻微撑高。
                            .height(48.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Palette.Fill)
                            .border(1.dp, if (inputFocused) Palette.Focus else Palette.Hairline, RoundedCornerShape(12.dp))
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                    ) {
                        // 占位文字: 输入框为空时显示, 与手机端 placeholder 同款; 有内容后被可见层盖住。
                        if (field.text.isEmpty()) {
                            androidx.compose.foundation.text.BasicText(
                                "发一条弹幕…",
                                style = TextStyle(color = Palette.SecondaryLabel, fontSize = 17.sp),
                                modifier = Modifier.align(Alignment.CenterStart),
                            )
                        }
                        // 可见层: 普通文字 + 内嵌表情位图; 透明文字层的占位符按序在这里替换成图。
                        val annotated = buildAnnotatedString {
                            var ei = 0
                            field.text.forEach { ch ->
                                if (ch == emotePlaceholder) {
                                    appendInlineContent("emote_$ei", inlineEmotes.getOrNull(ei)?.label ?: " ")
                                    ei++
                                } else append(ch)
                            }
                        }
                        val inlineContentMap: Map<String, InlineTextContent> = inlineEmotes.mapIndexed { i, emote ->
                            val ratio = if (emote.width > 0 && emote.height > 0) emote.width.toFloat() / emote.height else 1f
                            val emoteW = if (ratio > 0) 22.dp * ratio else 22.dp
                            val phW = with(localDensity) { emoteW.toSp() }
                            val phH = with(localDensity) { 22.dp.toSp() }
                            "emote_$i" to InlineTextContent(
                                // 占位宽高严格对齐内嵌表情位图(22dp × 宽高比): 透明层占位符按此宽排版,
                                // 可见层占位若与位图宽不一致, 位图排完后光标会逐表情向左错位(压进上一个表情里)。
                                placeholder = Placeholder(phW, phH, PlaceholderVerticalAlign.Center),
                                children = { EmoteThumb(emote, null, 22.dp) },
                            )
                        }.toMap()
                        // 自绘光标: 1000ms 周期线性相位硬切换(前半亮后半灭), 对齐手机端系统光标 blink 节奏;
                        // 不能用默认 tween 缓动: 相位非线性会让亮/灭两段时长不对称, 闪烁一快一慢显得别扭。
                        val cursorTransition = rememberInfiniteTransition(label = "cursor")
                        val cursorPhase by cursorTransition.animateFloat(
                            initialValue = 0f, targetValue = 1f,
                            animationSpec = infiniteRepeatable(tween(1000, easing = LinearEasing)),
                            label = "cursor-phase",
                        )
                        val cursorOn = cursorPhase < 0.5f
                        // 自绘光标定位: 前缀普通文字按字体实测宽 + 光标前已插入表情位图宽累加, 不走透明层占位符排版宽。
                        val measurer = rememberTextMeasurer()
                        val measureStyle = TextStyle(fontSize = 17.sp, fontWeight = FontWeight.Medium)
                        fun emoteWidthPx(em: Emote?): Float {
                            val ratio = if (em != null && em.width > 0 && em.height > 0) em.width.toFloat() / em.height else 1f
                            return with(localDensity) { (22.dp * ratio).toPx() }
                        }
                        var measureBuf = StringBuilder()
                        var cursorContentPx = 0f
                        var mi = 0
                        for (i in 0 until field.selection.start) {
                            val ch = field.text[i]
                            if (ch == emotePlaceholder) {
                                if (measureBuf.isNotEmpty()) {
                                    cursorContentPx += measurer.measure(measureBuf.toString(), measureStyle).size.width
                                    measureBuf.clear()
                                }
                                cursorContentPx += emoteWidthPx(inlineEmotes.getOrNull(mi)); mi++
                            } else measureBuf.append(ch)
                        }
                        if (measureBuf.isNotEmpty()) cursorContentPx += measurer.measure(measureBuf.toString(), measureStyle).size.width
                        BasicText(
                            text = annotated,
                            inlineContent = inlineContentMap,
                            maxLines = 1,
                            modifier = Modifier.fillMaxWidth()
                                .horizontalScroll(textScroll),
                            style = TextStyle(color = Palette.Label, fontSize = 17.sp, fontWeight = FontWeight.Medium),
                        )
                        BasicTextField(
                            value = field,
                            onValueChange = { v ->
                                // 长度按加权口径(表情4/半角1/全角2)卡 80: 超长则不采纳这次输入, 维持旧文本与光标;
                                // 占位符被删后同步回收对应表情。
                                var next = v
                                if (danmakuWeight(next.text, inlineEmotes) > DM_MAX_CHARS) next = field
                                val phCount = next.text.count { it == emotePlaceholder }
                                while (inlineEmotes.size > phCount) inlineEmotes.removeAt(inlineEmotes.size - 1)
                                field = next
                            },
                            modifier = Modifier.fillMaxWidth()
                                .horizontalScroll(textScroll)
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
                                .focusProperties { down = emoteFocusReq(); up = FocusRequester.Cancel; left = FocusRequester.Cancel }
                                .onKeyEvent { e ->
                                    if (e.type != KeyEventType.KeyDown) return@onKeyEvent false
                                    when (e.nativeKeyEvent.keyCode) {
                                        NativeKeyEvent.KEYCODE_DPAD_DOWN -> {
                                            runCatching { emoteFocusReq().requestFocus() }; true
                                        }
                                        // 遥控器左右键手动移动光标: 电视 IME 不把方向键喂给文本框, 默认走焦点搜索。
                                        // 遥控器左键只移光标, 不横向跳进表情排。
                                        NativeKeyEvent.KEYCODE_DPAD_LEFT -> {
                                            moveCursor(-1); true
                                        }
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
                                },
                            // 文字层透明: 文字/表情由上层 BasicText 绘制; 系统光标一并隐藏, 改用下方自绘竖线定位。
                            textStyle = TextStyle(color = Color.Transparent, fontSize = 17.sp, fontWeight = FontWeight.Medium),
                            cursorBrush = SolidColor(Color.Transparent),
                            singleLine = true,
                        )
                        // 自绘光标: 按实测前缀宽定位竖线, 与可见层位图对齐; 随输入框横滑同步偏移; 按相位闪烁。
                        if (inputFocused && cursorOn) {
                            Box(
                                Modifier
                                    .offset { IntOffset((cursorContentPx - textScroll.value).toInt(), 0) }
                                    .align(Alignment.CenterStart)
                                    .width(2.dp)
                                    .height(22.dp)
                                    .background(Color.White),
                            )
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                // 表情排: 最左切换钮 + 右侧表情格横滑; 不包外层长条气泡, 仅格自带小框(对齐手机端)。
                Box(
                    Modifier
                        .fillMaxWidth(),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(10.dp),
                    ) {
                        // 最左分类切换钮: 沿用 TV 暗色玻璃口径(不套手机端蓝底), 纯文字显示当前分类, 循环 系统→通用→房间→系统。
                        Pressable(
                            onClick = { switchCategory() },
                            focusRequester = switchReq,
                            onFocusState = { f -> if (f) { focusTarget = 5; DiagLog.i("弹幕弹窗切换钮聚焦: category=$activeCategory") } },
                            modifier = Modifier.focusProperties {
                                left = FocusRequester.Cancel
                                right = emoteReqs.firstOrNull() ?: FocusRequester.Cancel
                                up = focusRequester
                                down = sendReq
                            },
                        ) { state ->
                            val bg = if (state.focused) Palette.Focus else Palette.FillStrong
                            val fg = if (state.focused) Palette.OnFocus else Palette.SecondaryLabel
                            Box(
                                Modifier
                                    .width(90.dp)
                                    .height(40.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(bg),
                                contentAlignment = Alignment.Center,
                            ) {
                                androidx.compose.foundation.text.BasicText(
                                    categoryLabel(activeCategory),
                                    style = Type.Body.copy(color = fg),
                                )
                            }
                        }
                        // 当前分类表情格: 常驻一排, 横滑选择; 锁 40dp 高, 避免层把整排撑高。
                        // 渐隐对齐个性化壁纸: 离屏层挂在固定可视盒(非滚动 Row), DstIn 两端把表情格
                        // 擦到透明、露出背景; 蒙版不随滚动平移。贴边侧不画, 首末格完整。
                        Box(
                            Modifier
                                .weight(1f).height(40.dp)
                                .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                                .drawWithContent {
                                    drawContent()
                                    val atStart = emoteScroll.value <= 1
                                    val atEnd = emoteScroll.value >= emoteScroll.maxValue - 1
                                    val fade = 26.dp.toPx()
                                    val w = size.width.coerceAtLeast(1f)
                                    if (w > fade * 2) {
                                        if (!atStart) {
                                            drawRect(
                                                brush = Brush.horizontalGradient(0f to Color.Transparent, fade / w to Color.Black),
                                                topLeft = Offset(0f, 0f),
                                                size = Size(fade, size.height),
                                                blendMode = BlendMode.DstIn,
                                            )
                                        }
                                        if (!atEnd) {
                                            drawRect(
                                                brush = Brush.horizontalGradient((1f - fade / w) to Color.Black, 1f to Color.Transparent),
                                                topLeft = Offset(w - fade, 0f),
                                                size = Size(fade, size.height),
                                                blendMode = BlendMode.DstIn,
                                            )
                                        }
                                    }
                                },
                        ) {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(emoteScroll),
                                horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                        orderedEmotes.forEachIndexed { i, e ->
                            val req = emoteReqs.getOrNull(i) ?: FocusRequester()
                            val prevReq = if (i > 0) emoteReqs[i - 1] else switchReq
                            val nextReq = if (i < orderedEmotes.lastIndex) emoteReqs[i + 1] else FocusRequester.Cancel
                            // 系统黄脸保持正方小格; 通用/房间大表情多为长条, 格宽按位图宽高比自适应, 高度统一 40dp。
                            // 接口常缺宽高, 先兜底正方, 位图解码后由 EmoteThumb 回写真实比再放宽。
                            // 焦点缩放会让首格左缘超出滚动边界被裁, 这里关掉缩放避免高亮左端截断。
                            val isSys = e.category == "system"
                            val apiRatio = if (e.width > 0 && e.height > 0) e.width.toFloat() / e.height else 1f
                            var thumbRatio by remember(e.url) { mutableStateOf(apiRatio) }
                            val cellH = 40.dp
                            val cellW = if (isSys) 40.dp else (40.dp * thumbRatio).coerceIn(40.dp, 64.dp)
                            // 与普通按钮同一套 Pressable: 同一套可聚焦节点/焦点树保留/持焦高亮/选中音效,
                            // 避免裸 Box 在部分固件上拿不到焦点、高亮不亮。
                            Pressable(
                                onClick = {
                                    // 系统小表情插入混排; 通用/房间大表情直发(dmType=1)。
                                    // 大表情 msg 发 emoticon_unique(room_xxx/official_xxx), 且必须带 dm_type=1
                                    // (表情包弹幕); 缺 dm_type 服务端按普通弹幕处理, 回推 unique 明文。unique 空才退回 label。
                                    if (e.category == "system") insertEmote(e) else sendMsg(e.unique.ifBlank { e.label }, 1)
                                },
                                focusRequester = req,
                                focusedScale = 1f,
                                onFocusState = { f ->
                                    if (f) {
                                        focusTarget = 4; emoteFocusIndex = i
                                        DiagLog.i("弹幕弹窗表情格聚焦: idx=$i label=${e.label}")
                                    }
                                },
                                modifier = Modifier
                                    .size(cellW, cellH)
                                    .focusProperties {
                                        left = prevReq
                                        right = nextReq
                                        up = focusRequester
                                        down = sendReq
                                    },
                                onKey = { k ->
                                    if (k.type != KeyEventType.KeyDown) false
                                    else when (k.nativeKeyEvent.keyCode) {
                                        NativeKeyEvent.KEYCODE_DPAD_LEFT -> { runCatching { prevReq.requestFocus() }; true }
                                        NativeKeyEvent.KEYCODE_DPAD_RIGHT -> { runCatching { nextReq.requestFocus() }; true }
                                        NativeKeyEvent.KEYCODE_DPAD_UP -> { runCatching { focusRequester.requestFocus() }; true }
                                        else -> false
                                    }
                                },
                            ) { state ->
                                Box(
                                    Modifier
                                        .size(cellW, cellH)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(if (state.focused) Palette.Focus else Palette.Fill),
                                    contentAlignment = Alignment.Center,
                                ) { EmoteThumb(e, roomId, 28.dp, onRatio = { thumbRatio = it }) }
                            }
                        }
                    }
                }
                }
                }
                Spacer(Modifier.height(16.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(12.dp),
                ) {
                    Pressable(
                        onClick = dismiss,
                        focusRequester = cancelReq,
                        onFocusState = { f -> if (f) focusTarget = 1; DiagLog.i("弹幕弹窗按钮聚焦: 取消 focused=$f") },
                        modifier = Modifier.weight(1f).focusProperties { right = sendReq; up = emoteFocusReq() },
                        onKey = { e ->
                            if (e.type == KeyEventType.KeyDown && e.nativeKeyEvent.keyCode == NativeKeyEvent.KEYCODE_DPAD_UP) {
                                scope.launch { withFrameNanos { }; runCatching { emoteFocusReq().requestFocus() } }
                                true
                            } else false
                        },
                    ) { state ->
                        val bg by animateColorAsState(
                            if (state.focused) Palette.Focus else Palette.Fill,
                            tween(140, easing = Motion.EaseOut), label = "action-btn-bg",
                        )
                        val fg = if (state.focused) Palette.OnFocus else Color.White.copy(alpha = 0.9f)
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .smoothBackground({ bg }, 14.dp)
                                .height(40.dp)
                                .padding(horizontal = 12.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            BasicText("取消", style = Type.Body.copy(color = fg))
                        }
                    }
                    Pressable(
                        onClick = {
                            val msg = serializeText().trim()
                            when {
                                msg.isEmpty() -> onToast("请输入弹幕内容")
                                danmakuWeight(msg) > DM_MAX_CHARS -> onToast("弹幕内容过长")
                                roomId == null -> onToast("当前直播间未解析到房间号")
                                else -> sendMsg(msg, 0)
                            }
                        },
                        enabled = !sending,
                        focusRequester = sendReq,
                        onFocusState = { f -> if (f) focusTarget = 2; DiagLog.i("弹幕弹窗按钮聚焦: 发送 focused=$f") },
                        modifier = Modifier.weight(1f).focusProperties { left = cancelReq; up = emoteFocusReq() },
                        onKey = { e ->
                            if (e.type == KeyEventType.KeyDown && e.nativeKeyEvent.keyCode == NativeKeyEvent.KEYCODE_DPAD_UP) {
                                scope.launch { withFrameNanos { }; runCatching { emoteFocusReq().requestFocus() } }
                                true
                            } else false
                        },
                    ) { state ->
                        val bg by animateColorAsState(
                            if (state.focused) Palette.Focus else Palette.Fill,
                            tween(140, easing = Motion.EaseOut), label = "action-btn-bg",
                        )
                        val fg = if (state.focused) Palette.OnFocus else Color.White.copy(alpha = if (sending) 0.5f else 0.9f)
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .smoothBackground({ bg }, 14.dp)
                                .height(40.dp)
                                .padding(horizontal = 12.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            BasicText(
                                if (sending) "发送中…" else "发送",
                                style = Type.Body.copy(color = fg),
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 笑脸线条图标: 外圆描边 + 两眼 + 微笑弧, 与手机端 SVG 表情按钮同形。 */
@Composable
private fun EmoteFaceIcon(color: Color, size: androidx.compose.ui.unit.Dp = 24.dp) {
    Canvas(Modifier.size(size)) {
        val strokeW = size.toPx() * 0.09f
        val stroke = Stroke(width = strokeW)
        val cx = size.toPx() / 2; val cy = size.toPx() / 2
        val r = size.toPx() * 0.42f
        drawCircle(color = color, radius = r, style = stroke, center = Offset(cx, cy))
        val eyeR = size.toPx() * 0.055f
        val eyeDX = size.toPx() * 0.16f
        drawCircle(color = color, radius = eyeR, center = Offset(cx - eyeDX, cy - size.toPx() * 0.08f))
        drawCircle(color = color, radius = eyeR, center = Offset(cx + eyeDX, cy - size.toPx() * 0.08f))
        drawArc(
            color = color, startAngle = 20f, sweepAngle = 140f, useCenter = false, style = stroke,
            topLeft = Offset(cx - r * 0.7f, cy - r * 0.15f),
            size = Size(r * 1.4f, r * 1.1f),
        )
    }
}

/** 分类切换钮图标: 统一线性描边风格, system=笑脸 / official=五角星 / room=房子, 与手机端三 SVG 同形。 */
@Composable
private fun CategoryIcon(category: String, color: Color, size: androidx.compose.ui.unit.Dp = 16.dp) {
    Canvas(Modifier.size(size)) {
        val w = size.toPx(); val h = size.toPx()
        val strokeW = w * 0.14f
        val join = StrokeJoin.Round
        when (category) {
            "official" -> {
                // 通用: 对话气泡(聊天表情全集), 内补两条内容短横避免空心发虚。
                val b = Path()
                b.moveTo(w * 6.5f / 24f, h * 5.5f / 24f)
                b.lineTo(w * 17.5f / 24f, h * 5.5f / 24f)
                b.lineTo(w * 19f / 24f, h * 7f / 24f)
                b.lineTo(w * 19f / 24f, h * 11.5f / 24f)
                b.lineTo(w * 17.5f / 24f, h * 13f / 24f)
                b.lineTo(w * 11f / 24f, h * 13f / 24f)
                b.lineTo(w * 11f / 24f, h * 17f / 24f)
                b.lineTo(w * 8.5f / 24f, h * 15f / 24f)
                b.lineTo(w * 7f / 24f, h * 15f / 24f)
                b.lineTo(w * 5.5f / 24f, h * 13.5f / 24f)
                b.lineTo(w * 5.5f / 24f, h * 7f / 24f)
                b.close()
                drawPath(b, color = color, style = Stroke(width = strokeW, cap = StrokeCap.Round, join = join))
                val l1 = Path()
                l1.moveTo(w * 9f / 24f, h * 10.5f / 24f); l1.lineTo(w * 15f / 24f, h * 10.5f / 24f)
                drawPath(l1, color = color, style = Stroke(width = strokeW, cap = StrokeCap.Round))
                val l2 = Path()
                l2.moveTo(w * 9f / 24f, h * 12.5f / 24f); l2.lineTo(w * 12.5f / 24f, h * 12.5f / 24f)
                drawPath(l2, color = color, style = Stroke(width = strokeW, cap = StrokeCap.Round))
            }
            "room" -> {
                // 房间: 皇冠(主播专属), 冠尖实心点 + 底座粗线。
                val c = Path()
                c.moveTo(w * 5f / 24f, h * 16.5f / 24f)
                c.lineTo(w * 7f / 24f, h * 8.5f / 24f)
                c.lineTo(w * 12f / 24f, h * 12.5f / 24f)
                c.lineTo(w * 17f / 24f, h * 8.5f / 24f)
                c.lineTo(w * 19f / 24f, h * 16.5f / 24f)
                c.close()
                drawPath(c, color = color, style = Stroke(width = strokeW, cap = StrokeCap.Round, join = join))
                drawCircle(color = color, radius = w * 1.1f / 24f, center = Offset(w * 7f / 24f, h * 8.5f / 24f))
                drawCircle(color = color, radius = w * 1.1f / 24f, center = Offset(w * 17f / 24f, h * 8.5f / 24f))
                drawCircle(color = color, radius = w * 1.1f / 24f, center = Offset(w * 12f / 24f, h * 12.5f / 24f))
                val base = Path()
                base.moveTo(w * 6f / 24f, h * 19.5f / 24f)
                base.lineTo(w * 18f / 24f, h * 19.5f / 24f)
                drawPath(base, color = color, style = Stroke(width = strokeW, cap = StrokeCap.Round))
            }
            else -> {
                // system: 笑脸描边
                drawCircle(color = color, radius = w * 7.5f / 24f, center = Offset(w / 2, h / 2),
                    style = Stroke(width = strokeW))
                drawCircle(color = color, radius = w * 1.4f / 24f, center = Offset(w * 9f / 24f, h * 10f / 24f))
                drawCircle(color = color, radius = w * 1.4f / 24f, center = Offset(w * 15f / 24f, h * 10f / 24f))
                val smile = Path()
                smile.moveTo(w * 8.5f / 24f, h * 14.5f / 24f)
                smile.quadraticTo(w * 0.5f, h * 17f / 24f, w * 15.5f / 24f, h * 14.5f / 24f)
                drawPath(smile, color = color, style = Stroke(width = strokeW, cap = StrokeCap.Round))
            }
        }
    }
}

/** 表情图缩略缓存: system/official 全站表情长期保留; room 专属表情按直播间分组, 滚动保留最近 20 个直播间。 */
private const val ROOM_CACHE_ROOMS = 20
private val emoteLock = Any()
// system/official: 全站固定, 字节与位图长期保留, 不淘汰。
private val globalBmp = mutableMapOf<String, ImageBitmap>()
private val globalBytes = mutableMapOf<String, ByteArray>()
// room: 按直播间隔离, url → 字节/位图; roomOrder 记录最近访问的直播间次序。
private val roomBmp = mutableMapOf<Long, MutableMap<String, ImageBitmap>>()
private val roomBytes = mutableMapOf<Long, MutableMap<String, ByteArray>>()
private val roomOrder = ArrayDeque<Long>()

private fun Emote.isRoom() = category == "room"

private fun cachedBmp(emote: Emote, roomId: Long?): ImageBitmap? = synchronized(emoteLock) {
    if (emote.isRoom()) roomBmp[roomId]?.get(emote.url) else globalBmp[emote.url]
}

private fun trimRoomGroups() {
    while (roomOrder.size > ROOM_CACHE_ROOMS) {
        val old = roomOrder.removeFirst()
        roomBmp.remove(old)
        roomBytes.remove(old)
    }
}

private suspend fun loadThumb(emote: Emote, roomId: Long?, targetPx: Int): ImageBitmap? = withContext(Dispatchers.IO) {
    runCatching {
        val room = emote.isRoom()
        val rid = roomId ?: 0L
        val bytes = (if (room) synchronized(emoteLock) { roomBytes[rid]?.get(emote.url) }
        else synchronized(emoteLock) { globalBytes[emote.url] }) ?: run {
            val c = URL(emote.url).openConnection() as HttpURLConnection
            c.connectTimeout = 6_000; c.readTimeout = 6_000
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36")
            c.setRequestProperty("Referer", "https://live.bilibili.com/")
            val b = c.inputStream.use { it.readBytes() }; c.disconnect()
            if (room) synchronized(emoteLock) {
                if (roomId != null && !roomOrder.contains(rid)) roomOrder.addLast(rid)
                roomBytes.getOrPut(rid) { mutableMapOf() }[emote.url] = b
                trimRoomGroups()
            } else synchronized(emoteLock) { globalBytes[emote.url] = b }
            b
        }
        // 先读边界, 原图明显大于目标显示尺寸时按 2 的幂缩采样, 降解码内存与耗时。
        val bounds = BitmapFactory.Options()
        bounds.inJustDecodeBounds = true
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= targetPx || bounds.outHeight / (sample * 2) >= targetPx) sample *= 2
        val decode = BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decode)?.asImageBitmap()
        if (bmp != null) {
            if (room) synchronized(emoteLock) { roomBmp.getOrPut(rid) { mutableMapOf() }[emote.url] = bmp }
            else synchronized(emoteLock) { globalBmp[emote.url] = bmp }
        }
        bmp
    }.getOrNull()
}

@Composable
private fun EmoteThumb(emote: Emote, roomId: Long?, sizeDp: androidx.compose.ui.unit.Dp = 30.dp, onRatio: (Float) -> Unit = {}) {
    var bmp by remember(emote.url, roomId) { mutableStateOf(cachedBmp(emote, roomId)) }
    LaunchedEffect(emote.url, roomId) {
        if (bmp == null) bmp = loadThumb(emote, roomId, 64)
        // 接口常不带宽高: 位图解码后把真实宽高比回写给外层格宽, 长条大表情不再被兜底成正方。
        bmp?.let { onRatio(it.width.toFloat() / it.height.coerceAtLeast(1)) }
    }
    val ratio = if (emote.width > 0 && emote.height > 0) emote.width.toFloat() / emote.height else 1f
    val wDp = if (ratio > 0) sizeDp * ratio else sizeDp
    val cached = bmp
    if (cached != null) {
        Image(cached, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.size(wDp, sizeDp))
    } else {
        Spacer(Modifier.size(wDp, sizeDp))
    }
}

/** 发送失败文案统一口径(与手机端 H5 对齐): code=-1 归网络错误; 其余优先 B 站 message, 空则"发送失败", 并附错误码。 */
private fun dmFailText(code: Int, msg: String): String {
    if (code == -1) return "网络错误，请稍后重试"
    val base = msg.ifBlank { "发送失败" }
    return if (code != 0) "$base($code)" else base
}

/** 弹幕字符上限: 对齐 B 站口径, 半角(字母/数字/括号等 ASCII)占 1, 全角(汉字等)占 2。 */
private const val DM_MAX_CHARS = 80

/** 字符串加权: 半角 ASCII 算 1、全角算 2; 触发词 [xxx] 不做固定占位, 按发送文本实长逐字符计。 */
private fun weightOfString(s: String): Int =
    s.sumOf { if (it.code < 128) 1 else 2 }

/**
 * 弹幕加权长度: 内嵌占位符 [\uFFFC] 按其对应表情触发词 label 实长计; 其余字符半角 ASCII 算 1、全角算 2。
 * 与序列化回填后的发送文本同口径, 插入表情 / 输入中 / 发送前都按它校验, 不再按 String.length 或表情固定 4。
 * @param emotes 与占位符次序一一对应的内嵌表情; 输入中校验传 inlineEmotes, 回填文本校验传空表。
 */
private fun danmakuWeight(text: String, emotes: List<Emote> = emptyList()): Int {
    var w = 0
    var ei = 0
    for (ch in text) {
        if (ch == '\uFFFC') {
            w += weightOfString(emotes.getOrNull(ei)?.label ?: "")
            ei++
        } else {
            w += if (ch.code < 128) 1 else 2
        }
    }
    return w
}
