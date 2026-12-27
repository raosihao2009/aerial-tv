package app.orchard.tv.ui.components

import android.view.KeyEvent as NativeKeyEvent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import app.orchard.tv.system.Sounds
import app.orchard.tv.ui.theme.LocalReducedMotion
import app.orchard.tv.ui.theme.Motion

fun KeyEvent.isSelect(): Boolean = when (nativeKeyEvent.keyCode) {
    NativeKeyEvent.KEYCODE_DPAD_CENTER, NativeKeyEvent.KEYCODE_ENTER, NativeKeyEvent.KEYCODE_NUMPAD_ENTER,
    NativeKeyEvent.KEYCODE_BUTTON_A, NativeKeyEvent.KEYCODE_BUTTON_SELECT -> true
    else -> false
}

class PressState {
    var focused by mutableStateOf(false)
    var pressed by mutableStateOf(false)

    /** The press under way came from the remote; a finger on the control must not end it. */
    internal var byKey = false
}

/**
 * Takes taps that land on an overlay's panel, so they neither fall through to Home nor reach a
 * scrim around the panel that closes it.
 */
fun Modifier.consumeTaps(): Modifier = pointerInput(Unit) { detectTapGestures { } }

/**
 * A tap here closes the overlay. Add it only while the overlay is up: an idle pointer handler
 * still takes every touch from Home beneath it.
 */
fun Modifier.dismissOnTap(onDismiss: () -> Unit): Modifier = pointerInput(Unit) { detectTapGestures { onDismiss() } }

/**
 * A focusable control for the remote. It fires on key up, and only for a press that began on it:
 * when a long press opens a menu, the key-up that ends that press must not also choose the menu's
 * first item.
 *
 * A tap (touch screen or mouse, issue #60) does the same: it focuses the control and fires when the
 * finger lifts. Touches already go only to the control they began on, and a drag that turns into a
 * scroll cancels the tap.
 */
@Composable
fun Pressable(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    focusRequester: FocusRequester? = null,
    /** 显式方向焦点链; 写进内部同一个 focusProperties 块, 不要在外层再叠第二个 focusProperties。 */
    focusLeft: FocusRequester? = null,
    focusRight: FocusRequester? = null,
    focusUp: FocusRequester? = null,
    focusDown: FocusRequester? = null,
    focusedScale: Float = 1.06f,
    /**
     * 在焦点层上声明裁剪形状并由硬件裁剪(对齐 AppTile): 外层 alpha 走离屏合成时, 内层
     * 自绘的圆角背景会丢掉圆角只剩方角; 把 shape/clip 抬到这一层, 淡出/淡入全程保持圆角。
     */
    clipShape: Shape? = null,
    onKey: ((KeyEvent) -> Boolean)? = null,
    /**
     * 焦点变化的同步回调: 在 onFocusChanged 里当场调, 和 state.focused 同一帧生效。
     * 调用方如果靠 LaunchedEffect 拿这个信号, 外框/描边之类的联动会晚一帧以上,
     * 看起来就是"按钮先亮, 描边后到"。
     */
    onFocusState: ((Boolean) -> Unit)? = null,
    /**
     * 退场段保留持焦: 节点随整体淡出时, 不因为 disabled 把焦点摘走 —— 否则当前持焦按钮
     * 会在淡出中途先失焦、白底先行褪去, 用户看到一次"失焦过程"。其余按钮本就未持焦, 不受影响。
     */
    retainFocusWhenDisabled: Boolean = false,
    /**
     * 容忍"只收到抬起、没收到按下"的悬空松开: 锁屏等浮层刚弹出、首帧真实焦点还在下层时,
     * 第一个 DOWN 被时序丢掉、UP 才回到持焦按钮; 打开后只在持焦按钮上放行一次, 避免首下确定键落空。
     * 普通按钮不开: 长按弹菜单的悬空松开不能误选首项。
     */
    acceptLoneLift: Boolean = false,
    /**
     * 退场外观冻结: 与真实焦点解耦, 调用方传入"退场前是否持焦"。退场段缩放不缩回, 白底/尺寸
     * 随整体透明一起淡出, 等不可见后再允许摘焦恢复常态 —— 用户感知不到焦点变化。
     */
    heldFocused: Boolean = false,
    /**
     * What a screen reader says for this control (TalkBack, issue #1476). The texts inside are read
     * anyway; give it where the control shows only a glyph, or where the texts alone say too little.
     */
    label: String? = null,
    content: @Composable BoxScope.(PressState) -> Unit,
) {
    val state = remember { PressState() }
    val ownRequester = remember { FocusRequester() }
    val requester = focusRequester ?: ownRequester
    val click by rememberUpdatedState(onClick)
    val reduced = LocalReducedMotion.current
    val scale by animateFloatAsState(
        targetValue = when {
            reduced -> 1f
            state.pressed -> focusedScale - 0.05f
            state.focused || heldFocused -> focusedScale
            else -> 1f
        },
        animationSpec = if (state.pressed) tween(100, easing = Motion.EaseOut) else spring(dampingRatio = 1f, stiffness = 520f),
        label = "pressable-scale",
    )
    Box(
        modifier
            .focusRequester(requester)
            .onFocusChanged {
                if (it.isFocused && !state.focused) Sounds.focusMoved()
                state.focused = it.isFocused
                onFocusState?.invoke(it.isFocused)
                if (!it.isFocused) {
                    state.pressed = false
                    state.byKey = false
                }
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectTapGestures(
                    onPress = {
                        state.pressed = true
                        tryAwaitRelease()
                        if (!state.byKey) state.pressed = false
                    },
                    onTap = {
                        runCatching { requester.requestFocus() }
                        Sounds.select()
                        click()
                    },
                )
            }
            .onKeyEvent { e ->
                if (!enabled) return@onKeyEvent false
                if (onKey?.invoke(e) == true) return@onKeyEvent true
                if (!e.isSelect()) return@onKeyEvent false
                when (e.type) {
                    KeyEventType.KeyDown -> {
                        if (e.nativeKeyEvent.repeatCount == 0) {
                            state.pressed = true
                            state.byKey = true
                        }
                        true
                    }
                    KeyEventType.KeyUp -> {
                        val was = state.pressed && state.byKey
                        // 悬空松开: DOWN 被时序丢掉, UP 已回到本持焦按钮; 仅 select 键在持焦态放行一次。
                        val loneLift = acceptLoneLift && state.focused && e.isSelect()
                        state.pressed = false
                        state.byKey = false
                        if (was || loneLift) {
                            Sounds.select()
                            onClick()
                        }
                        true
                    }
                    else -> false
                }
            }
            // One node for the screen reader: the texts inside merge into it, and its click is the
            // control's own (TalkBack's double tap, or OK sent as an accessibility action).
            .semantics(mergeDescendants = true) {
                role = Role.Button
                label?.let { contentDescription = it }
                if (!enabled) disabled()
                onClick { Sounds.select(); click(); true }
            }
            .focusProperties {
                canFocus = enabled || retainFocusWhenDisabled
                if (focusLeft != null) left = focusLeft
                if (focusRight != null) right = focusRight
                if (focusUp != null) up = focusUp
                if (focusDown != null) down = focusDown
            }
            // 焦点节点始终保留, 仅用 canFocus 排除; 否则节点摘除会触发整棵焦点树失效重搜。
            // (上游这里是 .focusable(enabled), 那会摘节点, 本 fork 不吃这个。)
            .focusable()
            // After the focusable: the bounds a scroll container brings into view are then the
            // card's own, not the 8% larger ones of the focus animation, which made a sheet or
            // list shift a few pixels with every move of focus and settle back.
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                if (clipShape != null) {
                    shape = clipShape
                    clip = true
                }
            },
    ) { content(state) }
}
