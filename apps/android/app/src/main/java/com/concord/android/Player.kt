package com.concord.android

import android.content.pm.ActivityInfo
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.*
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlinx.coroutines.delay
import livekit.org.webrtc.RendererCommon
import livekit.org.webrtc.SurfaceViewRenderer
import kotlin.math.roundToInt

@Composable
private fun Immersive() {
    val activity = LocalActivity.current ?: return
    val orientation = androidx.compose.runtime.saveable.rememberSaveable { activity.requestedOrientation }
    DisposableEffect(activity) {
        val bars = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
        val behavior = bars.systemBarsBehavior
        bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars.hide(WindowInsetsCompat.Type.systemBars())
        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        onDispose {
            if (!activity.isChangingConfigurations) activity.requestedOrientation = orientation
            bars.systemBarsBehavior = behavior
            bars.show(WindowInsetsCompat.Type.systemBars())
        }
    }
}

@Composable
internal fun Player(screen: Screen, expanded: Boolean, modifier: Modifier, expand: (Boolean) -> Unit) {
    var zoom by remember(screen, expanded) { mutableFloatStateOf(1f) }
    var pan by remember(screen, expanded) { mutableStateOf(Offset.Zero) }
    var controls by remember(expanded) { mutableStateOf(true) }
    var fill by remember(expanded) { mutableStateOf(false) }
    if (expanded) {
        Immersive()
        LaunchedEffect(controls, zoom, fill) {
            delay(3500)
            controls = false
        }
    }
    Box(modifier.background(Color.Black).clipToBounds()
        .pointerInput(expanded) {
            detectTapGestures(
                onTap = { if (expanded) controls = !controls else expand(true) },
                onDoubleTap = {
                    if (!expanded) expand(true)
                    else {
                        zoom = if (zoom > 1f) 1f else 2f
                        pan = Offset.Zero
                    }
                })
        }
        .pointerInput(expanded) {
            if (expanded) detectTransformGestures { center, movement, factor, _ ->
                val next = (zoom * factor).coerceIn(1f, 5f)
                val anchor = center - Offset(size.width / 2f, size.height / 2f)
                val shift = anchor + (pan - anchor) * (next / zoom) + movement
                val dx = size.width * (next - 1) / 2
                val dy = size.height * (next - 1) / 2
                pan = Offset(shift.x.coerceIn(-dx, dx), shift.y.coerceIn(-dy, dy))
                zoom = next
            }
        }) {
        AndroidView(factory = { SurfaceViewRenderer(it).apply { screen.show(this) } },
            update = {
                it.setScalingType(if (fill) RendererCommon.ScalingType.SCALE_ASPECT_FILL
                    else RendererCommon.ScalingType.SCALE_ASPECT_FIT)
            },
            modifier = Modifier.fillMaxSize().layout { measurable, constraints ->
                // Size the native surface itself so zoom also works on older SurfaceViews.
                val w = constraints.maxWidth
                val h = constraints.maxHeight
                val child = measurable.measure(Constraints(0, (w * zoom).roundToInt(), 0, (h * zoom).roundToInt()))
                layout(w, h) {
                    fun position(space: Int, shift: Float) = if (space >= 0) space / 2
                        else (space / 2 + shift.roundToInt()).coerceIn(space, 0)
                    child.place(position(w - child.width, pan.x), position(h - child.height, pan.y))
                }
            }, onRelease = {
                screen.clear(it)
                it.release()
            })
        if (controls) Row(Modifier.align(Alignment.TopEnd)
            .then(if (expanded) Modifier.safeDrawingPadding() else Modifier).padding(6.dp)
            .background(Color.Black.copy(alpha = .8f), MaterialTheme.shapes.large),
            verticalAlignment = Alignment.CenterVertically) {
            if (expanded) {
                TextButton({ fill = !fill; zoom = 1f; pan = Offset.Zero }) {
                    Text(if (fill) "Ajustar" else "Preencher")
                }
                if (zoom > 1f) TextButton({ zoom = 1f; pan = Offset.Zero }) { Text("1×") }
            }
            TextButton({ expand(!expanded) }) { Text(if (expanded) "Voltar" else "Tela cheia") }
        }
    }
}
