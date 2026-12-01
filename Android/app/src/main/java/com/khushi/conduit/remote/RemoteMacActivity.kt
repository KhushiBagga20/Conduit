package com.khushi.conduit.remote

import android.content.Context
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.text.InputType
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.khushi.conduit.core.protocol.Frame
import com.khushi.conduit.core.protocol.InputEvent
import com.khushi.conduit.core.protocol.MediaType
import com.khushi.conduit.core.protocol.Outcome
import com.khushi.conduit.core.protocol.PhoneKey
import com.khushi.conduit.core.protocol.PointerButton
import com.khushi.conduit.core.protocol.VideoConfig
import com.khushi.conduit.core.protocol.VideoFrame
import com.khushi.conduit.link.LinkService
import com.khushi.conduit.ui.theme.ConduitTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The Mac's screen on the phone, to look at and to use.
 *
 * Tap to click, double-tap to double-click, touch and hold to right-click,
 * hold then drag to drag. One finger alone moves the pointer — or, zoomed
 * in, moves the picture. Two fingers scroll the Mac; pinch zooms the
 * picture here. The keyboard types on the Mac, and the volume keys set its
 * volume.
 */
class RemoteMacActivity : ComponentActivity(), LinkService.MacScreenListener {

    sealed interface Status {
        data object Connecting : Status
        data class Showing(val width: Int, val height: Int, val control: Boolean) : Status
        data class Stopped(val message: String) : Status
    }

    private val status = MutableStateFlow<Status>(Status.Connecting)
    @Volatile private var decoder: MacScreenDecoder? = null
    private var surface: Surface? = null
    private var started = false
    private lateinit var keyboard: KeyboardCatcher

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        keyboard = KeyboardCatcher(this)
        setContent {
            ConduitTheme(darkTheme = true) {
                val current by status.collectAsState()
                RemoteMacScreen(
                    status = current,
                    keyboard = keyboard,
                    onSurface = ::surfaceReady,
                    onSurfaceGone = ::surfaceGone,
                    onClose = { finish() },
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        startIfReady()
    }

    override fun onStop() {
        stopSession()
        super.onStop()
    }

    // The volume keys set the Mac's volume while its screen is up.
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean = volumeKey(keyCode, true) || super.onKeyDown(keyCode, event)

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean = volumeKey(keyCode, false) || super.onKeyUp(keyCode, event)

    private fun volumeKey(keyCode: Int, down: Boolean): Boolean {
        val key = when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> PhoneKey.VOLUME_UP
            KeyEvent.KEYCODE_VOLUME_DOWN -> PhoneKey.VOLUME_DOWN
            else -> return false
        }
        LinkService.input(InputEvent.Key(key, down))
        return true
    }

    // Session

    private fun surfaceReady(surface: Surface) {
        this.surface = surface
        startIfReady()
    }

    private fun surfaceGone() {
        stopSession()
        surface?.release()
        surface = null
    }

    private fun startIfReady() {
        val surface = surface ?: return
        if (started || !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) return
        started = true
        status.value = Status.Connecting
        decoder = MacScreenDecoder(surface) { LinkService.askMacForKeyframe() }
        // Sharp enough to read a menu on a phone; past that only more to send.
        LinkService.startMacScreen(this, maxWidth = 1920, maxHeight = 1920) { outcome, payload ->
            fun int(key: String) = (payload?.get(key) as? JsonPrimitive)?.intOrNull
            status.value = when (outcome) {
                Outcome.Success -> Status.Showing(int("width") ?: 1920, int("height") ?: 1200,
                    (payload?.get("control") as? JsonPrimitive)?.booleanOrNull == true)
                is Outcome.Failure -> Status.Stopped(outcome.error.message)
                null -> Status.Stopped("Your Mac didn't answer.")
            }
        }
    }

    private fun stopSession() {
        if (!started) return
        started = false
        LinkService.stopMacScreen(this)
        decoder?.release()
        decoder = null
    }

    override fun onMedia(frame: Frame) {
        val decoder = decoder ?: return
        when (frame.type) {
            MediaType.VIDEO_CONFIG -> VideoConfig.from(frame)?.let(decoder::configure)
            MediaType.VIDEO_FRAME -> VideoFrame.from(frame)?.let(decoder::decode)
        }
    }

    override fun onStopped(reason: String) {
        status.value = Status.Stopped(reason)
    }
}

/** Where the Mac's picture sits on the phone, and how far it is zoomed. */
private class Picture(val left: Float, val top: Float, val width: Float, val height: Float) {
    var scale by mutableFloatStateOf(1f)
    var x by mutableFloatStateOf(0f)
    var y by mutableFloatStateOf(0f)

    /** A point on the phone's screen as 0–65535 across the Mac's, or null off the picture. */
    fun toMac(point: Offset): Pair<Int, Int>? {
        val u = (point.x - left - x) / (width * scale)
        val v = (point.y - top - y) / (height * scale)
        if (u !in 0f..1f || v !in 0f..1f) return null
        return (u * 65535).roundToInt() to (v * 65535).roundToInt()
    }

    /** Keep the zoomed picture covering its place: no black edges dragged in. */
    fun clamp() {
        scale = scale.coerceIn(1f, 5f)
        x = x.coerceIn(width * (1 - scale), 0f)
        y = y.coerceIn(height * (1 - scale), 0f)
    }
}

@Composable
private fun RemoteMacScreen(
    status: RemoteMacActivity.Status,
    keyboard: KeyboardCatcher,
    onSurface: (Surface) -> Unit,
    onSurfaceGone: () -> Unit,
    onClose: () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black)) {
        val density = LocalDensity.current
        val showing = status as? RemoteMacActivity.Status.Showing
        val aspect = showing?.let { it.width.toFloat() / it.height } ?: (16f / 10f)
        val boxWidth = with(density) { maxWidth.toPx() }
        val boxHeight = with(density) { maxHeight.toPx() }
        val fitWidth = if (boxWidth / boxHeight > aspect) boxHeight * aspect else boxWidth
        val fitHeight = fitWidth / aspect
        val view = remember(fitWidth, fitHeight) {
            Picture((boxWidth - fitWidth) / 2, (boxHeight - fitHeight) / 2, fitWidth, fitHeight)
        }
        val hostView = LocalView.current

        AndroidView(
            factory = { context ->
                TextureView(context).apply {
                    surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                        override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) =
                            onSurface(Surface(texture))
                        override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = Unit
                        override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                            onSurfaceGone()
                            return true
                        }
                        override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
                    }
                }
            },
            modifier = Modifier
                .offset { IntOffset(view.left.roundToInt(), view.top.roundToInt()) }
                .size(with(density) { fitWidth.toDp() }, with(density) { fitHeight.toDp() })
                .graphicsLayer {
                    transformOrigin = TransformOrigin(0f, 0f)
                    scaleX = view.scale
                    scaleY = view.scale
                    translationX = view.x
                    translationY = view.y
                },
        )

        // The keyboard's anchor: invisible, but focusable for the IME.
        AndroidView(factory = { keyboard }, modifier = Modifier.size(1.dp))

        Box(
            Modifier
                .fillMaxSize()
                .pointerInput(view, showing?.control) {
                    if (showing == null) return@pointerInput
                    macGestures(view, control = showing.control,
                        onLongPress = { hostView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) })
                },
        )

        when (status) {
            RemoteMacActivity.Status.Connecting -> Column(
                Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                CircularProgressIndicator(color = Color.White)
                Text("Asking your Mac for its screen…", color = Color.White)
            }
            is RemoteMacActivity.Status.Stopped -> Text(
                status.message,
                color = Color.White,
                textAlign = TextAlign.Center,
                modifier = Modifier.align(Alignment.Center).padding(32.dp),
            )
            is RemoteMacActivity.Status.Showing -> if (!status.control) {
                Text(
                    "Looking only. To control it, allow Conduit on the Mac in System Settings → Privacy & Security → Accessibility.",
                    color = Color.White,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(12.dp)
                        .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(8.dp))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
        }

        Row(
            Modifier
                .align(Alignment.BottomEnd)
                .navigationBarsPadding()
                .padding(12.dp)
                .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(24.dp)),
        ) {
            if (showing?.control == true) {
                IconButton(onClick = { keyboard.toggle() }) {
                    Icon(Icons.Rounded.Keyboard, contentDescription = "Type on the Mac", tint = Color.White)
                }
            }
            IconButton(onClick = onClose) {
                Icon(Icons.Rounded.Close, contentDescription = "Stop showing the Mac", tint = Color.White)
            }
        }
    }
}

/**
 * Touches on the picture, turned into what a mouse would do there. A
 * gesture is decided in its first moments: lifted at once is a click, held
 * still is a right-click or the start of a drag, moved is the pointer (or
 * the picture, zoomed in), and a second finger is a scroll or a zoom.
 */
private suspend fun androidx.compose.ui.input.pointer.PointerInputScope.macGestures(
    view: Picture,
    control: Boolean,
    onLongPress: () -> Unit,
) {
    fun pointTo(position: Offset) {
        if (!control) return
        view.toMac(position)?.let { (x, y) -> LinkService.input(InputEvent.PointerAt(x, y)) }
    }
    fun button(button: PointerButton, down: Boolean) {
        if (control) LinkService.input(InputEvent.Button(button, down))
    }

    awaitEachGesture {
        val first = awaitFirstDown(requireUnconsumed = false)
        pointTo(first.position)

        // The first moments decide what kind of gesture this is.
        val opening = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
            var decided: String? = null
            while (decided == null) {
                val event = awaitPointerEvent()
                val change = event.changes.firstOrNull { it.id == first.id }
                decided = when {
                    event.changes.count(PointerInputChange::pressed) > 1 -> "two"
                    change == null || !change.pressed -> "up"
                    (change.position - first.position).getDistance() > viewConfiguration.touchSlop -> "move"
                    else -> null
                }
            }
            decided
        } ?: "hold"

        when (opening) {
            "up" -> {
                button(PointerButton.LEFT, true)
                button(PointerButton.LEFT, false)
            }
            "hold" -> {
                onLongPress()
                var dragging = false
                while (true) {
                    val event = awaitPointerEvent()
                    val change = event.changes.firstOrNull { it.id == first.id } ?: break
                    if (!change.pressed) break
                    if (!dragging && (change.position - first.position).getDistance() > viewConfiguration.touchSlop) {
                        dragging = true
                        button(PointerButton.LEFT, true)
                    }
                    if (dragging) pointTo(change.position)
                    change.consume()
                }
                if (dragging) {
                    button(PointerButton.LEFT, false)
                } else {
                    button(PointerButton.RIGHT, true)
                    button(PointerButton.RIGHT, false)
                }
            }
            "move" -> {
                var last = first.position
                while (true) {
                    val event = awaitPointerEvent()
                    if (event.changes.count(PointerInputChange::pressed) > 1) break
                    val change = event.changes.firstOrNull { it.id == first.id } ?: break
                    if (!change.pressed) break
                    if (view.scale > 1f) {
                        view.x += change.position.x - last.x
                        view.y += change.position.y - last.y
                        view.clamp()
                    } else {
                        pointTo(change.position)
                    }
                    last = change.position
                    change.consume()
                }
            }
            "two" -> {
                var lastCentroid: Offset? = null
                var lastSpan: Float? = null
                var firstSpan: Float? = null
                var zooming = false
                var scrollRest = Offset.Zero
                while (true) {
                    val event = awaitPointerEvent()
                    val pressed = event.changes.filter(PointerInputChange::pressed)
                    if (pressed.size < 2) break
                    val centroid = pressed.fold(Offset.Zero) { sum, it -> sum + it.position } / pressed.size.toFloat()
                    val span = pressed.map { (it.position - centroid).getDistance() }.average().toFloat()
                    val previousCentroid = lastCentroid
                    val previousSpan = lastSpan
                    if (previousCentroid != null && previousSpan != null && previousSpan > 0f) {
                        val ratio = span / previousSpan
                        // Fingers spreading or closing by a tenth is a pinch;
                        // anything less is a scroll.
                        if (!zooming && abs(span / (firstSpan ?: span) - 1f) > 0.1f) zooming = true
                        if (zooming) {
                            // Zoom about the fingers, here on the phone.
                            val anchorX = centroid.x - view.left
                            val anchorY = centroid.y - view.top
                            val before = view.scale
                            view.scale = (view.scale * ratio).coerceIn(1f, 5f)
                            val applied = view.scale / before
                            view.x = anchorX - (anchorX - view.x) * applied + (centroid.x - previousCentroid.x)
                            view.y = anchorY - (anchorY - view.y) * applied + (centroid.y - previousCentroid.y)
                            view.clamp()
                        } else if (control) {
                            // Scroll the Mac by what the fingers moved.
                            scrollRest += centroid - previousCentroid
                            val dx = scrollRest.x.toInt()
                            val dy = scrollRest.y.toInt()
                            if (dx != 0 || dy != 0) {
                                LinkService.input(InputEvent.Scroll(dx.toShort(), dy.toShort()))
                                scrollRest -= Offset(dx.toFloat(), dy.toFloat())
                            }
                        }
                    }
                    lastCentroid = centroid
                    lastSpan = span
                    if (firstSpan == null) firstSpan = span
                    pressed.forEach(PointerInputChange::consume)
                }
            }
        }
    }
}

/**
 * Takes the phone's keyboard and types what it gives on the Mac. Text goes
 * as text — any language — and Delete and Return as the keys they are.
 * Asked for without suggestions, so each key arrives as it is pressed rather
 * than as a word composed later.
 */
private class KeyboardCatcher(context: Context) : android.view.View(context) {

    private var shown = false

    init {
        isFocusable = true
        isFocusableInTouchMode = true
    }

    fun toggle() {
        val input = context.getSystemService(InputMethodManager::class.java)
        if (shown) {
            input.hideSoftInputFromWindow(windowToken, 0)
        } else {
            requestFocus()
            input.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
        }
        shown = !shown
    }

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN or
            EditorInfo.IME_ACTION_NONE
        return object : BaseInputConnection(this, false) {
            override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
                send(text.toString())
                return true
            }

            override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean {
                // Some keyboards compose even when asked not to: type each
                // as it comes.
                send(text.toString())
                return true
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                repeat(beforeLength.coerceAtMost(64)) { LinkService.pressOnMac("delete") }
                return true
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    when (event.keyCode) {
                        KeyEvent.KEYCODE_DEL -> LinkService.pressOnMac("delete")
                        KeyEvent.KEYCODE_ENTER -> LinkService.pressOnMac("return")
                        KeyEvent.KEYCODE_TAB -> LinkService.pressOnMac("tab")
                        KeyEvent.KEYCODE_DPAD_LEFT -> LinkService.pressOnMac("left")
                        KeyEvent.KEYCODE_DPAD_RIGHT -> LinkService.pressOnMac("right")
                        KeyEvent.KEYCODE_DPAD_UP -> LinkService.pressOnMac("up")
                        KeyEvent.KEYCODE_DPAD_DOWN -> LinkService.pressOnMac("down")
                        else -> event.unicodeChar.takeIf { it > 0 }?.let { send(it.toChar().toString()) }
                    }
                }
                return true
            }
        }
    }

    private fun send(text: String) {
        if (text.isEmpty()) return
        // Return arrives as a newline from some keyboards.
        text.split('\n').forEachIndexed { index, part ->
            if (index > 0) LinkService.pressOnMac("return")
            if (part.isNotEmpty()) LinkService.typeOnMac(part)
        }
    }
}
