package dev.sphere360.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.sphere360.app.data.SessionStore
import dev.sphere360.app.data.SettingsRepository
import dev.sphere360.app.diag.Diagnostics
import dev.sphere360.app.flavor.Flavor
import dev.sphere360.app.processing.ProcessingBus
import dev.sphere360.app.processing.ProcessingService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.random.Random

/** Shown right after capture: live stitching progress with "Finish in the background". */
@Composable
fun ProcessingScreen(sessionId: String, onBackground: () -> Unit, onOpen: (panoId: String) -> Unit) {
    val ctx = LocalContext.current
    val view = LocalView.current
    val clipboard = LocalClipboardManager.current
    val status by ProcessingBus.status.collectAsState()
    // the live status, or – if this screen was opened later – what the session file says
    var stored by remember { mutableStateOf<ProcessingBus.Status?>(null) }
    LaunchedEffect(sessionId, status) {
        if (status?.sessionId == sessionId) return@LaunchedEffect
        stored = withContext(Dispatchers.IO) {
            SessionStore.load(ctx, sessionId)?.let { s ->
                when (s.status) {
                    SessionStore.STATUS_FAILED -> ProcessingBus.Status(sessionId, ProcessingBus.Phase.FAILED, error = s.error)
                    SessionStore.STATUS_DONE -> ProcessingBus.Status(sessionId, ProcessingBus.Phase.DONE, 1f, panoId = s.panoId)
                    else -> null
                }
            }
        }
    }
    val mine = status?.takeIf { it.sessionId == sessionId } ?: stored
    var copied by remember { mutableStateOf(false) }
    // keep the screen on while the user watches (the work itself runs in a service either way)
    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
    val settings by SettingsRepository.get(ctx).flow.collectAsState()
    var quip by remember { mutableIntStateOf(Random.nextInt(Flavor.loading.size)) }
    LaunchedEffect(settings.flavorText) {
        while (settings.flavorText) {
            delay(4500)
            quip = (quip + 1) % Flavor.loading.size
        }
    }
    BackHandler { onBackground() }

    Column(
        Modifier.fillMaxSize().safeDrawingPadding().padding(28.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        PhoneGlyph(landscape = false, color = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.height(20.dp))
        when (mine?.phase) {
            ProcessingBus.Phase.DONE -> {
                if (settings.flavorText) {
                    Text(Flavor.DONE_TITLE, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    Text(Flavor.DONE_TEXT, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 6.dp))
                    Text(Flavor.DONE_CLAP, fontStyle = FontStyle.Italic, style = MaterialTheme.typography.bodySmall)
                } else {
                    Text("Your 360° photo is ready", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.height(24.dp))
                Button(onClick = { mine?.panoId?.let(onOpen) }, modifier = Modifier.fillMaxWidth().height(52.dp)) { Text("Open") }
            }
            ProcessingBus.Phase.FAILED -> {
                Text("Stitching failed", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                if (settings.flavorText) Text(Flavor.FAILED_TEXT, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 6.dp))
                Text(mine?.error ?: "", textAlign = TextAlign.Center, modifier = Modifier.padding(top = 8.dp))
                Spacer(Modifier.height(24.dp))
                Button(
                    onClick = { ProcessingService.enqueue(ctx, sessionId, safe = true) },
                    modifier = Modifier.fillMaxWidth().height(52.dp)
                ) { Text("Retry in safe mode") }
                Text(
                    if (settings.flavorText) Flavor.SAFE_MODE_TEXT
                    else "Safe mode uses less memory and fewer cores (max. 6144 px wide).",
                    style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center,
                    modifier = Modifier.padding(top = 4.dp, bottom = 8.dp)
                )
                OutlinedButton(onClick = { ProcessingService.enqueue(ctx, sessionId) }) { Text("Try again normally") }
                TextButton(onClick = {
                    clipboard.setText(AnnotatedString(Diagnostics.report(ctx)))
                    copied = true
                }) { Text(if (copied) "Error report copied" else "Copy error report") }
                TextButton(onClick = onBackground) { Text("Back to home") }
            }
            ProcessingBus.Phase.CANCELLED -> {
                Text("Stitching cancelled", style = MaterialTheme.typography.headlineSmall)
                Text("Your photos are kept – you can stitch them later from the home screen.", textAlign = TextAlign.Center)
                Spacer(Modifier.height(24.dp))
                Button(onClick = onBackground) { Text("Back to home") }
            }
            else -> {
                val f = mine?.fraction ?: 0f
                Text("Building your 360° photo", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(18.dp))
                LinearProgressIndicator(progress = { f }, modifier = Modifier.fillMaxWidth().height(8.dp))
                Spacer(Modifier.height(10.dp))
                Text(
                    (mine?.stage?.takeIf { it.isNotEmpty() } ?: "Waiting to start") + " · ${(f * 100).toInt()} %",
                    style = MaterialTheme.typography.bodyMedium
                )
                if (settings.flavorText) {
                    Spacer(Modifier.height(14.dp))
                    Crossfade(targetState = quip, label = "quip") { i ->
                        Text(
                            Flavor.loading[i], style = MaterialTheme.typography.bodyMedium, fontStyle = FontStyle.Italic,
                            color = MaterialTheme.colorScheme.primary, textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    "Quality first: this takes about 1–3 minutes on a Snapdragon 8 Elite. You can leave – " +
                        "progress stays in the notification and you get a pop-up when it is done.",
                    style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(28.dp))
                Button(onClick = onBackground, modifier = Modifier.fillMaxWidth().height(52.dp)) { Text("Finish in the background") }
                Spacer(Modifier.height(8.dp))
                OutlinedButton(onClick = { ProcessingService.cancel(ctx) }) { Text("Cancel stitching") }
            }
        }
    }
}
