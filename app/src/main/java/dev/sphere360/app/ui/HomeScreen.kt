package dev.sphere360.app.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.sphere360.app.capture.CameraController
import dev.sphere360.app.capture.CaptureMode
import dev.sphere360.app.capture.CapturePlanner
import dev.sphere360.app.data.PanoInfo
import dev.sphere360.app.data.PanoStore
import dev.sphere360.app.data.SessionData
import dev.sphere360.app.data.SessionStore
import dev.sphere360.app.data.SettingsRepository
import dev.sphere360.app.flavor.Flavor
import dev.sphere360.app.processing.ProcessingBus
import dev.sphere360.app.processing.ProcessingService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    onCapture: (CaptureMode) -> Unit,
    onGallery: () -> Unit,
    onSettings: () -> Unit,
    onOpenProcessing: (String) -> Unit,
) {
    val ctx = LocalContext.current
    val status by ProcessingBus.status.collectAsState()
    val repo = remember { SettingsRepository.get(ctx) }
    val settings by repo.flow.collectAsState()
    var refresh by remember { mutableIntStateOf(0) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val obs = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) refresh++ }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs) }
    }
    var panos by remember { mutableStateOf<List<PanoInfo>>(emptyList()) }
    var pending by remember { mutableStateOf<List<SessionData>>(emptyList()) }
    var latestThumb by remember { mutableStateOf<ImageBitmap?>(null) }
    var shots by remember { mutableStateOf(0 to 0) }
    LaunchedEffect(refresh, status?.phase) {
        withContext(Dispatchers.IO) {
            val p = PanoStore.list(ctx)
            panos = p
            val busy = status?.takeIf { it.phase == ProcessingBus.Phase.RUNNING || it.phase == ProcessingBus.Phase.QUEUED }?.sessionId
            pending = SessionStore.listPending(ctx).filter { it.id != busy }
            latestThumb = p.firstOrNull()?.let { info ->
                runCatching { BitmapFactory.decodeFile(PanoStore.thumbFile(ctx, info.id).path)?.asImageBitmap() }.getOrNull()
            }
        }
    }
    LaunchedEffect(settings.overlap, settings.captureNadir, settings.resolutionMode) {
        shots = withContext(Dispatchers.IO) {
            runCatching {
                val c = CameraController(ctx.applicationContext)
                val s = c.selectCamera(settings)
                c.release()
                if (s == null) 0 to 0 else {
                    val pp = CapturePlanner.plan(s.fovLongDeg, s.fovShortDeg, CaptureMode.PORTRAIT, settings.overlap.toDouble(), settings.captureNadir)
                    val pl = CapturePlanner.plan(s.fovLongDeg, s.fovShortDeg, CaptureMode.LANDSCAPE, settings.overlap.toDouble(), settings.captureNadir)
                    pp.targets.size to pl.targets.size
                }
            }.getOrDefault(0 to 0)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Sphere 360", fontWeight = FontWeight.Bold) },
                actions = { IconButton(onClick = onSettings) { Icon(Icons.Filled.Settings, "Settings") } }
            )
        }
    ) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            if (settings.flavorText) {
                val greeting = remember { Flavor.homeGreetings.random() }
                Text(greeting, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
            }
            val st = status
            if (st != null && (st.phase == ProcessingBus.Phase.RUNNING || st.phase == ProcessingBus.Phase.QUEUED)) {
                Card(Modifier.fillMaxWidth().clickable { onOpenProcessing(st.sessionId) }) {
                    Column(Modifier.padding(16.dp)) {
                        Text("Stitching in the background…", style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.height(8.dp))
                        LinearProgressIndicator(progress = { st.fraction }, modifier = Modifier.fillMaxWidth())
                        Spacer(Modifier.height(6.dp))
                        Text("${st.stage} · ${(st.fraction * 100).toInt()} %", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            if (pending.isNotEmpty()) {
                Card(Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("${pending.size} capture(s) not stitched yet", style = MaterialTheme.typography.titleSmall)
                            Text("Saved for later, or a stitch that didn't finish", style = MaterialTheme.typography.bodySmall)
                        }
                        TextButton(onClick = {
                            pending.forEach { ProcessingService.enqueue(ctx, it.id) }
                            onOpenProcessing(pending.first().id)
                        }) { Text("Stitch") }
                        TextButton(onClick = {
                            pending.forEach { SessionStore.delete(ctx, it.id) }
                            refresh++
                        }) { Text("Delete") }
                    }
                }
            }

            Text("New 360° photo", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            CaptureCard(
                title = "Vertical",
                subtitle = (if (shots.first > 0) "${shots.first} photos · " else "") + "phone upright – most detail, recommended",
                landscape = false
            ) { onCapture(CaptureMode.PORTRAIT) }
            CaptureCard(
                title = "Horizontal",
                subtitle = (if (shots.second > 0) "${shots.second} photos · " else "") + "phone sideways – fewer photos, faster",
                landscape = true
            ) { onCapture(CaptureMode.LANDSCAPE) }

            Text("Gallery", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Card(Modifier.fillMaxWidth().clickable(onClick = onGallery)) {
                Column {
                    Box(Modifier.fillMaxWidth().aspectRatio(2f).clip(RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp))) {
                        val thumb = latestThumb
                        if (thumb != null) {
                            Image(thumb, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                        } else {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Text(
                                    if (settings.flavorText) Flavor.EMPTY_GALLERY else "No 360° photos yet",
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.padding(16.dp)
                                )
                            }
                        }
                    }
                    Text(
                        "${panos.size} photo${if (panos.size == 1) "" else "s"} · open gallery",
                        style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(16.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun CaptureCard(title: String, subtitle: String, landscape: Boolean, onClick: () -> Unit) {
    Card(
        Modifier.fillMaxWidth().clickable(onClick = onClick),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
    ) {
        Row(Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
            PhoneGlyph(landscape, MaterialTheme.colorScheme.onPrimaryContainer)
            Spacer(Modifier.width(18.dp))
            Column {
                Text(title, style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onPrimaryContainer)
                Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onPrimaryContainer)
            }
        }
    }
}
