package dev.sphere360.app.ui

import android.graphics.SurfaceTexture
import android.view.HapticFeedbackConstants
import android.view.TextureView
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.sphere360.app.capture.CaptureEngine
import dev.sphere360.app.capture.CaptureMode
import dev.sphere360.app.capture.EngineState
import dev.sphere360.app.capture.OverlayDot
import dev.sphere360.app.capture.OverlayState
import dev.sphere360.app.data.SessionStore
import dev.sphere360.app.data.SettingsRepository
import dev.sphere360.app.flavor.Flavor
import kotlinx.coroutines.isActive
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

@Composable
fun CaptureScreen(mode: CaptureMode, onFinished: (sessionId: String) -> Unit, onCancel: () -> Unit) {
    val ctx = LocalContext.current
    val view = LocalView.current
    val repo = remember { SettingsRepository.get(ctx) }
    val scope = rememberCoroutineScope()
    val engine = remember { CaptureEngine(ctx.applicationContext, mode, repo.current, scope) }
    var overlay by remember { mutableStateOf(OverlayState()) }
    var showTutorial by remember { mutableStateOf(!repo.current.tutorialSeen) }
    var confirmExit by remember { mutableStateOf(false) }
    var finishing by remember { mutableStateOf(false) }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val obs = LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_RESUME -> engine.resume()
                Lifecycle.Event.ON_PAUSE -> engine.pause()
                else -> Unit
            }
        }
        lifecycle.addObserver(obs)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) engine.resume()
        view.keepScreenOn = true
        onDispose {
            lifecycle.removeObserver(obs)
            view.keepScreenOn = false
            engine.release()
        }
    }

    LaunchedEffect(engine) {
        while (isActive) {
            withFrameNanos { t -> overlay = if (showTutorial) OverlayState(hint = "") else engine.tick(t) }
        }
    }
    LaunchedEffect(engine.shotCounter) {
        if (engine.shotCounter > 0) view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
    }
    LaunchedEffect(engine.state) {
        if (engine.state == EngineState.DONE && !finishing) {
            finishing = true
            engine.persist(SessionStore.STATUS_CAPTURED)
            onFinished(engine.sessionId)
        }
    }
    BackHandler { if (engine.frameCount > 0) confirmExit = true else { engine.discard(); onCancel() } }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        Box(Modifier.align(Alignment.Center).fillMaxWidth().aspectRatio(3f / 4f)) {
            AndroidView(
                factory = { c ->
                    TextureView(c).apply {
                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) = engine.onSurfaceAvailable(st)
                            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = Unit
                            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean { engine.onSurfaceDestroyed(); return true }
                            override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                        }
                    }
                },
                modifier = Modifier.fillMaxSize()
            )
            GuidanceOverlay(overlay, Modifier.fillMaxSize())
        }

        // ---- HUD
        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { if (engine.frameCount > 0) confirmExit = true else { engine.discard(); onCancel() } }) {
                    Icon(Icons.Filled.Close, "Cancel", tint = Color.White)
                }
                Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                    val total = engine.totalTargets.coerceAtLeast(1)
                    Text(
                        "${engine.captured.size} / ${engine.totalTargets} photos · " +
                            if (mode == CaptureMode.PORTRAIT) "vertical" else "horizontal",
                        color = Color.White, style = MaterialTheme.typography.labelLarge
                    )
                    Spacer(Modifier.height(4.dp))
                    LinearProgressIndicator(
                        progress = { engine.captured.size.toFloat() / total },
                        modifier = Modifier.fillMaxWidth().height(6.dp)
                    )
                }
                IconButton(onClick = { engine.undoLast() }, enabled = engine.frameCount > 0 && !engine.busy) {
                    Icon(Icons.Filled.Refresh, "Undo last photo", tint = if (engine.frameCount > 0) Color.White else Color.Gray)
                }
                IconButton(onClick = { showTutorial = true }) { Icon(Icons.Filled.Info, "How it works", tint = Color.White) }
            }
            if (engine.exposureLabel.isNotEmpty()) {
                Text(
                    engine.exposureLabel, color = Color.White.copy(alpha = 0.8f), fontSize = 12.sp,
                    modifier = Modifier.padding(start = 56.dp)
                )
            }
            Spacer(Modifier.weight(1f))
            val hint = if (engine.state == EngineState.ERROR) engine.message else overlay.hint
            if (hint.isNotEmpty()) {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Text(
                        hint, color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
                        modifier = Modifier
                            .rotate(overlay.hudRotation)
                            .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(14.dp))
                            .padding(horizontal = 16.dp, vertical = 10.dp)
                    )
                }
            }
            Spacer(Modifier.height(18.dp))
            if (engine.frameCount >= 6 && engine.state == EngineState.READY) {
                TextButton(
                    onClick = { finishing = true; engine.persist(SessionStore.STATUS_CAPTURED); onFinished(engine.sessionId) },
                    modifier = Modifier.align(Alignment.CenterHorizontally)
                ) { Text("Stop here and stitch what I have", color = Color.White.copy(alpha = 0.85f)) }
            }
        }

        if (showTutorial) {
            TutorialDialog(mode, repo.current.flavorText) {
                showTutorial = false
                repo.update { it.copy(tutorialSeen = true) }
            }
        }
        if (confirmExit) {
            AlertDialog(
                onDismissRequest = { confirmExit = false },
                title = { Text("Discard this sphere?") },
                text = {
                    Text(
                        if (repo.current.flavorText) Flavor.discardText(engine.frameCount)
                        else "You have taken ${engine.frameCount} photos. They will be deleted."
                    )
                },
                confirmButton = { TextButton(onClick = { confirmExit = false; engine.discard(); onCancel() }) { Text("Discard") } },
                dismissButton = { TextButton(onClick = { confirmExit = false }) { Text("Keep shooting") } }
            )
        }
    }
}

@Composable
private fun GuidanceOverlay(o: OverlayState, modifier: Modifier) {
    Canvas(modifier) {
        val cx = size.width / 2
        val cy = size.height / 2
        fun toPx(x: Float, y: Float) = Offset(cx + x * cx, cy + y * cy)
        val r = size.minDimension * 0.06f

        // targets
        for (d in o.dots) {
            val p = toPx(d.x, d.y)
            when (d.kind) {
                OverlayDot.CAPTURED -> drawCircle(Color(0x8836D07A), r * 0.35f, p)
                OverlayDot.NEXT -> {
                    drawCircle(Color(0xFFFFB300), r * 0.55f, p)
                    drawCircle(Color.White, r * 0.9f, p, style = Stroke(r * 0.12f))
                }
                else -> drawCircle(Color.White.copy(alpha = 0.55f), r * 0.28f, p)
            }
        }
        // reticle in the centre
        val ring = if (o.aligned) Color(0xFF36D07A) else Color.White
        drawCircle(ring, r, Offset(cx, cy), style = Stroke(r * 0.14f))
        if (o.holdProgress > 0f) {
            drawArc(
                Color(0xFF36D07A), -90f, 360f * o.holdProgress, useCenter = false,
                topLeft = Offset(cx - r * 1.35f, cy - r * 1.35f),
                size = androidx.compose.ui.geometry.Size(r * 2.7f, r * 2.7f),
                style = Stroke(r * 0.22f, cap = StrokeCap.Round)
            )
        }
        // roll level bar
        if (o.rollBad) {
            val len = r * 4
            rotate(o.rollErrorDeg, Offset(cx, cy)) {
                drawLine(Color(0xFFFF7043), Offset(cx - len, cy), Offset(cx + len, cy), strokeWidth = r * 0.12f)
            }
        }
        // arrow to the next target when it is off screen
        o.arrowAngle?.let { a ->
            val dist = min(cx, cy) * 0.55f
            val tip = Offset(cx + cos(a) * dist, cy + sin(a) * dist)
            val back = Offset(cx + cos(a) * (dist - r * 2.4f), cy + sin(a) * (dist - r * 2.4f))
            val nx = -sin(a); val ny = cos(a)
            val path = Path().apply {
                moveTo(tip.x, tip.y)
                lineTo(back.x + nx * r * 1.1f, back.y + ny * r * 1.1f)
                lineTo(back.x - nx * r * 1.1f, back.y - ny * r * 1.1f)
                close()
            }
            drawPath(path, Color(0xFFFFB300))
            drawLine(Color(0xFFFFB300), Offset(cx + cos(a) * r * 1.4f, cy + sin(a) * r * 1.4f), back, strokeWidth = r * 0.35f, cap = StrokeCap.Round)
        }
    }
}

@Composable
private fun TutorialDialog(mode: CaptureMode, flavor: Boolean, onDone: () -> Unit) {
    var page by remember { mutableIntStateOf(0) }
    val pages = listOf(
        "Stand on one spot" to "Hold the phone ${if (mode == CaptureMode.PORTRAIT) "upright" else "sideways"} and turn " +
            "the phone around its camera lens – not around your body. Keep your feet still and move the phone, " +
            "not yourself. This is what makes the photos line up without ghosting.",
        "Aim at the dot" to "Move the white circle onto the orange dot. Hold still for a moment – the photo is " +
            "taken automatically. An arrow shows the way when the next dot is off-screen.",
        "Cover the whole sphere" to "Follow the dots: around the horizon, then up, straight up, down and straight " +
            "down. Afterwards the photos are stitched on the phone – you can keep using your phone meanwhile.",
    )
    AlertDialog(
        onDismissRequest = {},
        title = { Text(pages[page].first) },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
                TutorialAnimation(page, mode)
                Text(pages[page].second)
                if (flavor) {
                    Text(
                        Flavor.tutorialFootnotes[page], style = MaterialTheme.typography.bodySmall,
                        fontStyle = androidx.compose.ui.text.font.FontStyle.Italic,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    pages.indices.forEach { i ->
                        Box(
                            Modifier.size(8.dp).background(
                                if (i == page) MaterialTheme.colorScheme.primary else Color.Gray, RoundedCornerShape(4.dp)
                            )
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = { if (page < pages.size - 1) page++ else onDone() }) {
                Text(if (page < pages.size - 1) "Next" else "Start")
            }
        },
        dismissButton = { TextButton(onClick = onDone) { Text("Skip") } }
    )
}

@Composable
private fun TutorialAnimation(page: Int, mode: CaptureMode) {
    val t by rememberInfiniteTransition(label = "tut").animateFloat(
        0f, 1f, infiniteRepeatable(tween(2400, easing = LinearEasing), RepeatMode.Restart), label = "t"
    )
    val primary = MaterialTheme.colorScheme.primary
    Canvas(Modifier.width(220.dp).height(140.dp)) {
        val cx = size.width / 2
        val cy = size.height / 2
        when (page) {
            0 -> {
                // top view: a person (circle) and a phone orbiting the lens point, not the body
                drawCircle(Color.Gray, size.height * 0.16f, Offset(cx, cy + size.height * 0.22f))
                val a = t * 2 * Math.PI.toFloat()
                val lens = Offset(cx, cy - size.height * 0.05f)
                drawCircle(primary, 4.dp.toPx(), lens)
                val ph = Offset(lens.x + cos(a) * 18.dp.toPx(), lens.y + sin(a) * 18.dp.toPx())
                drawLine(primary, lens, ph, strokeWidth = 3.dp.toPx())
                drawCircle(primary.copy(alpha = 0.3f), 18.dp.toPx(), lens, style = Stroke(1.5f.dp.toPx()))
            }
            1 -> {
                val dot = Offset(cx + size.width * 0.22f, cy - size.height * 0.15f)
                val p = (t * 1.4f).coerceAtMost(1f)
                val ret = Offset(cx + (dot.x - cx) * p, cy + (dot.y - cy) * p)
                drawCircle(Color(0xFFFFB300), 8.dp.toPx(), dot)
                drawCircle(if (p >= 1f) Color(0xFF36D07A) else Color.White, 16.dp.toPx(), ret, style = Stroke(2.dp.toPx()))
            }
            else -> {
                // rings of dots on a sphere, filling up over time
                val rings = listOf(-0.45f, 0f, 0.45f)
                var k = 0
                val shown = (t * 30).toInt()
                for (ry in rings) {
                    val n = 9
                    for (i in 0 until n) {
                        val ang = i.toFloat() / n * 2 * Math.PI.toFloat()
                        val rx = size.width * 0.38f * cos(ry * 1.6f)
                        val p = Offset(cx + cos(ang) * rx, cy + ry * size.height * 0.7f + sin(ang) * 6.dp.toPx())
                        drawCircle(if (k < shown) Color(0xFF36D07A) else Color.White.copy(alpha = 0.5f), 4.dp.toPx(), p)
                        k++
                    }
                }
            }
        }
    }
}
