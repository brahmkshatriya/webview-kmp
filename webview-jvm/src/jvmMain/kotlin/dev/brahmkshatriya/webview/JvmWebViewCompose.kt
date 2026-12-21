package dev.brahmkshatriya.webview

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusTarget
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.skiaCanvas
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import androidx.compose.ui.input.pointer.isAltPressed
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isMetaPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode

@Composable
public fun PlatformWebView(
    controller: WebViewController,
    modifier: Modifier,
) {
    val renderable = controller as? JvmRenderableWebViewController
        ?: error("The selected JVM WebView backend cannot be rendered")
    val density = LocalDensity.current.density
    val focusRequester = remember { FocusRequester() }
    val frame by renderable.frames.collectAsState()
    val image = remember(frame?.serial) {
        frame?.let {
            Image.makeRaster(
                ImageInfo(it.width, it.height, ColorType.BGRA_8888, ColorAlphaType.OPAQUE),
                it.pixels,
                it.stride,
            )
        }
    }

    DisposableEffect(image) {
        onDispose { image?.close() }
    }
    DisposableEffect(renderable) {
        onDispose { renderable.setViewport(0, 0, 1f) }
    }

    Layout(
        content = {},
        modifier = modifier
            .focusRequester(focusRequester)
            .onFocusChanged { renderable.setFocused(it.isFocused) }
            .focusTarget()
            .onSizeChanged { size ->
                renderable.setViewport(size.width, size.height, density)
            }
            .pointerInput(renderable) {
                awaitPointerEventScope {
                    while (true) {
                        handlePointerEvent(awaitPointerEvent(), renderable, focusRequester)
                    }
                }
            }
            .onKeyEvent { event -> handleKeyEvent(event, renderable) }
            .drawBehind { drawWebViewFrame(image) },
    ) { _, constraints ->
        layout(constraints.minWidth, constraints.minHeight) {}
    }
}

@Suppress("UnnecessaryOptInAnnotation") // PointerEvent.button requires ExperimentalComposeUiApi
@OptIn(ExperimentalComposeUiApi::class)
private fun handlePointerEvent(
    event: PointerEvent,
    renderable: JvmRenderableWebViewController,
    focusRequester: FocusRequester,
) {
    val change = event.changes.firstOrNull() ?: return
    val x = change.position.x.toInt()
    val y = change.position.y.toInt()
    val time = change.uptimeMillis.toInt()
    val modifiers = pointerModifierMask(event.keyboardModifiers)
    when (event.type) {
        PointerEventType.Move, PointerEventType.Enter, PointerEventType.Exit -> {
            renderable.pointerMotion(x, y, time, modifiers)
        }
        PointerEventType.Press -> {
            focusRequester.requestFocus()
            renderable.pointerButton(x, y, time, pointerButtonNumber(event.button), true, modifiers)
            change.consume()
        }
        PointerEventType.Release -> {
            renderable.pointerButton(x, y, time, pointerButtonNumber(event.button), false, modifiers)
            change.consume()
        }
        PointerEventType.Scroll -> {
            val delta = change.scrollDelta
            renderable.scroll(
                x = x,
                y = y,
                timeMillis = time,
                deltaX = delta.x.toDouble(),
                deltaY = delta.y.toDouble(),
                modifiers = modifiers,
            )
            change.consume()
        }
        else -> Unit
    }
}

private fun handleKeyEvent(
    event: KeyEvent,
    renderable: JvmRenderableWebViewController,
): Boolean {
    val pressed = when (event.type) {
        KeyEventType.KeyDown -> true
        KeyEventType.KeyUp -> false
        else -> return false
    }
    val nativeKey = mapComposeKey(event.key)
    val rawCodePoint = event.utf16CodePoint
    val codePoint = if (rawCodePoint in 0x20..0x10FFFF && rawCodePoint != 0x7f) rawCodePoint else 0
    if (nativeKey < 0L && codePoint == 0) return false
    renderable.key(nativeKey, codePoint, pressed, keyModifierMask(event))
    return true
}

private fun DrawScope.drawWebViewFrame(image: Image?) {
    drawRect(Color.White)
    val current = image ?: return
    if (size.width <= 0f || size.height <= 0f) return
    drawIntoCanvas { canvas ->
        val native = canvas.skiaCanvas
        native.save()
        native.clipRect(Rect.makeWH(size.width, size.height))
        native.drawImageRect(
            current,
            Rect.makeWH(current.width.toFloat(), current.height.toFloat()),
            Rect.makeWH(size.width, size.height),
            SamplingMode.LINEAR,
            null,
            true,
        )
        native.restore()
    }
}

private fun pointerButtonNumber(button: PointerButton?): Int = when (button) {
    PointerButton.Secondary -> 3
    PointerButton.Tertiary -> 2
    else -> 1
}

private fun pointerModifierMask(modifiers: PointerKeyboardModifiers): Int {
    var mask = 0
    if (modifiers.isCtrlPressed) mask = mask or 1
    if (modifiers.isShiftPressed) mask = mask or 2
    if (modifiers.isAltPressed) mask = mask or 4
    if (modifiers.isMetaPressed) mask = mask or 8
    return mask
}

private fun keyModifierMask(event: KeyEvent): Int {
    var mask = 0
    if (event.isCtrlPressed) mask = mask or 1
    if (event.isShiftPressed) mask = mask or 2
    if (event.isAltPressed) mask = mask or 4
    if (event.isMetaPressed) mask = mask or 8
    return mask
}

private fun mapComposeKey(key: Key): Long = when (key) {
    Key.A -> 0L
    Key.B -> 11L
    Key.C -> 8L
    Key.D -> 2L
    Key.E -> 14L
    Key.F -> 3L
    Key.G -> 5L
    Key.H -> 4L
    Key.I -> 34L
    Key.J -> 38L
    Key.K -> 40L
    Key.L -> 37L
    Key.M -> 46L
    Key.N -> 45L
    Key.O -> 31L
    Key.P -> 35L
    Key.Q -> 12L
    Key.R -> 15L
    Key.S -> 1L
    Key.T -> 17L
    Key.U -> 32L
    Key.V -> 9L
    Key.W -> 13L
    Key.X -> 7L
    Key.Y -> 16L
    Key.Z -> 6L
    Key.Zero -> 29L
    Key.One -> 18L
    Key.Two -> 19L
    Key.Three -> 20L
    Key.Four -> 21L
    Key.Five -> 23L
    Key.Six -> 22L
    Key.Seven -> 26L
    Key.Eight -> 28L
    Key.Nine -> 25L
    Key.Enter, Key.NumPadEnter -> 36L
    Key.Tab -> 48L
    Key.Spacebar -> 49L
    Key.Backspace -> 51L
    Key.Escape -> 53L
    Key.Delete -> 117L
    Key.DirectionLeft -> 123L
    Key.DirectionRight -> 124L
    Key.DirectionDown -> 125L
    Key.DirectionUp -> 126L
    Key.MoveHome -> 115L
    Key.MoveEnd -> 119L
    Key.PageUp -> 116L
    Key.PageDown -> 121L
    Key.CtrlLeft -> 59L
    Key.CtrlRight -> 62L
    Key.ShiftLeft -> 56L
    Key.ShiftRight -> 60L
    Key.AltLeft -> 58L
    Key.AltRight -> 61L
    Key.MetaLeft -> 55L
    Key.MetaRight -> 54L
    else -> -1L
}
