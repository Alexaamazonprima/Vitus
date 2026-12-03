package dev.sphere360.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.sphere360.app.data.ExposureStops
import dev.sphere360.app.data.SessionData
import dev.sphere360.app.data.SessionStore
import dev.sphere360.app.data.SettingsRepository
import dev.sphere360.app.flavor.Flavor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Shown when the last photo is taken: stitch now (and watch), stitch in the background, keep the photos
 * for later, or throw them away. Nothing starts until the user picks.
 */
@Composable
fun CaptureCompleteScreen(
    sessionId: String,
    onStitchNow: () -> Unit,
    onStitchBackground: () -> Unit,
    onLater: () -> Unit,
    onDiscard: () -> Unit,
) {
    val ctx = LocalContext.current
    val settings by SettingsRepository.get(ctx).flow.collectAsState()
    var session by remember { mutableStateOf<SessionData?>(null) }
    var chosen by remember { mutableStateOf(false) }
    var confirmDiscard by remember { mutableStateOf(false) }
    LaunchedEffect(sessionId) {
        session = withContext(Dispatchers.IO) { SessionStore.load(ctx, sessionId) }
    }
    BackHandler { if (!chosen) { chosen = true; onLater() } }

    fun pick(action: () -> Unit) {
        if (chosen) return
        chosen = true
        action()
    }

    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.height(12.dp))
        PhoneGlyph(landscape = session?.mode == "LANDSCAPE", color = MaterialTheme.colorScheme.primary)
        Text(
            if (settings.flavorText) Flavor.CAPTURED_TITLE else "All photos taken",
            style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center
        )
        session?.let { s -> Text(summary(s), style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center) }
        if (settings.flavorText) {
            Text(
                Flavor.CAPTURED_TEXT, style = MaterialTheme.typography.bodyMedium, fontStyle = FontStyle.Italic,
                color = MaterialTheme.colorScheme.primary, textAlign = TextAlign.Center
            )
        }
        Spacer(Modifier.height(8.dp))
        Option(
            "Stitch now",
            "Watch it being built – about 1–3 minutes. Keep the app open.",
            primary = true,
        ) { pick(onStitchNow) }
        Option(
            "Stitch in the background",
            "Use your phone as normal. Progress is in the notification and you get a pop-up when it's ready.",
        ) { pick(onStitchBackground) }
        Option(
            "Later",
            "Keep the photos. Stitch them whenever you like from the home screen.",
        ) { pick(onLater) }
        TextButton(onClick = { if (!chosen) confirmDiscard = true }) {
            Text("Discard these photos", color = MaterialTheme.colorScheme.error)
        }
    }

    if (confirmDiscard) {
        val n = session?.frames?.size ?: 0
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text("Discard photos?") },
            text = { Text(if (settings.flavorText) Flavor.discardText(n) else "The $n photos will be deleted.") },
            confirmButton = {
                TextButton(onClick = { confirmDiscard = false; pick(onDiscard) }) {
                    Text("Discard", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { confirmDiscard = false }) { Text("Keep") } },
        )
    }
}

@Composable
private fun Option(title: String, subtitle: String, primary: Boolean = false, onClick: () -> Unit) {
    val colors = if (primary) {
        CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
        )
    } else {
        CardDefaults.cardColors()
    }
    Card(Modifier.fillMaxWidth().clickable(onClick = onClick), colors = colors) {
        Column(Modifier.padding(horizontal = 18.dp, vertical = 14.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(2.dp))
            Text(
                subtitle, style = MaterialTheme.typography.bodySmall,
                color = if (primary) MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.85f) else Color.Unspecified
            )
        }
    }
}

/** "29 photos · ISO 50–200 · 1/1000–1/120 s". */
private fun summary(s: SessionData): String {
    val parts = ArrayList<String>()
    parts += "${s.frames.size} photos"
    val isos = s.frames.map { it.iso }.filter { it > 0 }
    if (isos.isNotEmpty()) {
        val lo = isos.min(); val hi = isos.max()
        parts += if (lo == hi) "ISO $lo" else "ISO $lo–$hi"
    }
    val exps = s.frames.map { it.exposureNs }.filter { it > 0 }
    if (exps.isNotEmpty()) {
        val fast = ExposureStops.shutterLabel(exps.min())
        val slow = ExposureStops.shutterLabel(exps.max())
        parts += if (fast == slow) fast else "$fast – $slow"
    }
    return parts.joinToString(" · ")
}
