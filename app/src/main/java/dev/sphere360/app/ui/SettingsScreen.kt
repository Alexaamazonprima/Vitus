package dev.sphere360.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.sphere360.app.capture.CameraController
import dev.sphere360.app.data.AppSettings
import dev.sphere360.app.data.DeviceProfile
import dev.sphere360.app.data.ExposureMode
import dev.sphere360.app.data.ExposureStops
import dev.sphere360.app.data.FocusMode
import dev.sphere360.app.data.ResolutionMode
import dev.sphere360.app.data.SettingsRepository
import dev.sphere360.app.diag.Diagnostics
import dev.sphere360.app.flavor.Flavor
import android.widget.Toast
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(onBack: () -> Unit, onShowPermissions: () -> Unit) {
    val ctx = LocalContext.current
    val repo = remember { SettingsRepository.get(ctx) }
    val s by repo.flow.collectAsState()
    var cameraInfo by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        cameraInfo = withContext(Dispatchers.IO) {
            runCatching {
                val c = CameraController(ctx.applicationContext)
                val d = c.selectCamera(repo.current)?.description ?: "No back camera found"
                c.release()
                d
            }.getOrDefault("")
        }
    }
    val maxWidth = remember { DeviceProfile.maxOutputWidth(ctx) }
    fun upd(t: (AppSettings) -> AppSettings) = repo.update(t)
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    var report by remember { mutableStateOf<String?>(null) }
    report?.let { r ->
        AlertDialog(
            onDismissRequest = { report = null },
            title = { Text("Diagnostics") },
            text = {
                Text(
                    r, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace,
                    modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())
                )
            },
            confirmButton = {
                TextButton(onClick = { clipboard.setText(AnnotatedString(r)); report = null }) { Text("Copy") }
            },
            dismissButton = { TextButton(onClick = { report = null }) { Text("Close") } }
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } }
            )
        }
    ) { pad ->
        Column(Modifier.fillMaxSize().padding(pad).verticalScroll(rememberScrollState())) {
            Section("Exposure")
            Text(
                "Every photo is metered on its own, so the sky and the ground are both exposed well; " +
                    "the stitcher evens the photos out and merges them.",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
            )
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                val modes = listOf(ExposureMode.AUTO to "Automatic", ExposureMode.LIMITS to "Limits", ExposureMode.MANUAL to "Manual")
                modes.forEachIndexed { i, (m, label) ->
                    SegmentedButton(
                        selected = s.exposureMode == m,
                        onClick = { upd { it.copy(exposureMode = m) } },
                        shape = SegmentedButtonDefaults.itemShape(index = i, count = modes.size),
                    ) { Text(label) }
                }
            }
            when (s.exposureMode) {
                ExposureMode.AUTO -> {
                    Hint(
                        "Lowest possible ISO, shutter never slower than 1/100 s. When the ISO is already at its " +
                            "minimum (50), the shutter simply gets faster instead."
                    )
                    EvSlider(s.evCompensation) { v -> upd { it.copy(evCompensation = v) } }
                }
                ExposureMode.LIMITS -> {
                    val isoStops = ExposureStops.iso
                    StopSlider(
                        "Maximum ISO", isoStops.map { "ISO $it" }, ExposureStops.nearestIsoIndex(s.maxIso)
                    ) { i -> upd { it.copy(maxIso = isoStops[i]) } }
                    val sh = ExposureStops.shutterNs
                    StopSlider(
                        "Slowest shutter speed", sh.map { ExposureStops.shutterLabel(it) },
                        ExposureStops.nearestShutterIndex(s.maxExposureNs)
                    ) { i -> upd { it.copy(maxExposureNs = sh[i]) } }
                    Hint(
                        "The app stays at the lowest ISO and only raises it (up to your maximum) when the shutter " +
                            "would otherwise have to be slower than your limit. In bright light at ISO 50 it uses a faster " +
                            "shutter. Faster limit = sharper handheld photos, but more ISO noise in the dark."
                    )
                    EvSlider(s.evCompensation) { v -> upd { it.copy(evCompensation = v) } }
                }
                ExposureMode.MANUAL -> {
                    val sh = ExposureStops.shutterNs
                    StopSlider(
                        "Shutter speed", sh.map { ExposureStops.shutterLabel(it) },
                        ExposureStops.nearestShutterIndex(s.manualExposureNs)
                    ) { i -> upd { it.copy(manualExposureNs = sh[i]) } }
                    val isoStops = ExposureStops.iso
                    StopSlider(
                        "ISO", isoStops.map { "ISO $it" }, ExposureStops.nearestIsoIndex(s.manualIso)
                    ) { i -> upd { it.copy(manualIso = isoStops[i]) } }
                    Hint(
                        "Every photo uses exactly these values – the sky and the ground are not balanced per photo. " +
                            "The preview shows the result live."
                    )
                }
            }
            ChoiceRow(
                "Focus",
                listOf(
                    FocusMode.AUTO_EACH to "Autofocus before every photo (recommended)",
                    FocusMode.HYPERFOCAL to "Fixed: hyperfocal (sharp from ~2 m to ∞)",
                    FocusMode.INFINITY to "Fixed: infinity (landscapes)",
                ),
                s.focusMode
            ) { v -> upd { it.copy(focusMode = v) } }
            ChoiceRow(
                "Sensor resolution",
                listOf(
                    ResolutionMode.BINNED to "Binned 12.5 MP (cleaner, recommended)",
                    ResolutionMode.FULL to "Largest the camera offers to apps",
                ),
                s.resolutionMode
            ) { v -> upd { it.copy(resolutionMode = v) } }

            Section("Capture")
            SliderRow("Overlap between photos", "${(s.overlap * 100).roundToInt()} %", s.overlap, 0.25f, 0.45f, 3) { v ->
                upd { it.copy(overlap = (v * 20).roundToInt() / 20f) }
            }
            ChoiceRow(
                "Aim precision",
                listOf(1.5f to "Precise (1.5°)", 2.0f to "Normal (2°)", 3.0f to "Relaxed (3°)"),
                s.aimTolerance
            ) { v -> upd { it.copy(aimTolerance = v) } }
            SwitchRow("Photograph the floor (nadir)", "Off = the spot under your feet is filled in smoothly", s.captureNadir) { v ->
                upd { it.copy(captureNadir = v) }
            }
            SwitchRow("Shutter sound", null, s.shutterSound) { v -> upd { it.copy(shutterSound = v) } }

            Section("Output")
            ChoiceRow(
                "360° photo size",
                listOf(6144 to "6144 × 3072 (19 MP)", 8192 to "8192 × 4096 (34 MP)", 12288 to "12288 × 6144 (75 MP)")
                    .filter { it.first <= maxWidth },
                s.outputWidth
            ) { v -> upd { it.copy(outputWidth = v) } }
            SliderRow("JPEG quality", "${s.jpegQuality}", s.jpegQuality.toFloat(), 85f, 100f, 14) { v ->
                upd { it.copy(jpegQuality = v.roundToInt()) }
            }

            Section("Saving")
            FolderRow(s.saveFolder) { v -> upd { it.copy(saveFolder = v) } }
            SwitchRow("Save to device gallery automatically", "Copied as a 360° photo when stitching finishes", s.autoSaveToGallery) { v ->
                upd { it.copy(autoSaveToGallery = v) }
            }
            SwitchRow(
                "Google Photos automatically",
                "Saves to the gallery folder above (Google Photos backs it up if that folder has backup on) " +
                    "and adds an \"Upload to Google Photos\" button to the finished-notification.",
                s.autoGooglePhotos
            ) { v -> upd { it.copy(autoGooglePhotos = v) } }
            SwitchRow("Keep source photos", "Keeps the individual frames after stitching (uses storage)", s.keepSourceFrames) { v ->
                upd { it.copy(keepSourceFrames = v) }
            }

            Section("Fun")
            SwitchRow(
                "Anime easter eggs",
                "Evangelion, Bakemonogatari & Scum's Wish lines on the stitching and capture screens. " +
                    "Text only – never touches your photo.",
                s.flavorText
            ) { v -> upd { it.copy(flavorText = v) } }

            Section("Help")
            ClickRow("Show the capture tutorial again") { upd { it.copy(tutorialSeen = false) } }
            ClickRow("Permissions & battery settings") { onShowPermissions() }

            Section("Diagnostics")
            Hint("If stitching fails or the app closes, the reason is recorded here. Copy the report and send it along with your bug report.")
            ClickRow("Show diagnostics report") {
                scope.launch { report = withContext(Dispatchers.IO) { Diagnostics.report(ctx) } }
            }
            ClickRow("Copy diagnostics report") {
                scope.launch {
                    val r = withContext(Dispatchers.IO) { Diagnostics.report(ctx) }
                    clipboard.setText(AnnotatedString(r))
                    Toast.makeText(ctx, "Report copied", Toast.LENGTH_SHORT).show()
                }
            }
            ClickRow("Clear diagnostics") {
                Diagnostics.clear(ctx)
                Toast.makeText(ctx, "Diagnostics cleared", Toast.LENGTH_SHORT).show()
            }
            if (cameraInfo.isNotEmpty()) {
                Text(
                    "Camera: $cameraInfo" + (if (DeviceProfile.isXiaomi15) "\nDevice profile: Xiaomi 15 (Light Fusion 900)" else "") +
                        (if (s.flavorText) "\n\n${Flavor.MAGI_FOOTER}\n\n${Flavor.HANEKAWA_FOOTER}" else ""),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(16.dp)
                )
            }
            Spacer(Modifier.height(32.dp))
        }
    }
}

@Composable
private fun Hint(text: String) {
    Text(
        text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
    )
}

@Composable
private fun EvSlider(value: Float, onChange: (Float) -> Unit) {
    SliderRow("Exposure compensation", "%+.1f EV".format(value), value, -2f, 2f, 11) { v ->
        onChange((v * 3).roundToInt() / 3f)
    }
}

/** A slider over discrete stops (ISO values, shutter speeds); the label follows the thumb while dragging. */
@Composable
private fun StopSlider(title: String, labels: List<String>, index: Int, onChange: (Int) -> Unit) {
    var local by remember(index) { mutableFloatStateOf(index.toFloat()) }
    val shown = labels[local.roundToInt().coerceIn(0, labels.size - 1)]
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        Row {
            Text(title, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            Text(shown, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
        }
        Slider(
            value = local,
            onValueChange = { local = it },
            onValueChangeFinished = { onChange(local.roundToInt().coerceIn(0, labels.size - 1)) },
            valueRange = 0f..(labels.size - 1).toFloat(),
            steps = (labels.size - 2).coerceAtLeast(0),
        )
        Row {
            Text(labels.first(), style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f))
            Text(labels.last(), style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
private fun Section(title: String) {
    Text(
        title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 22.dp, bottom = 4.dp)
    )
}

@Composable
private fun SwitchRow(title: String, desc: String?, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable { onChange(!value) }.padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (desc != null) Text(desc, style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked = value, onCheckedChange = onChange)
    }
}

@Composable
private fun ClickRow(title: String, onClick: () -> Unit) {
    Text(
        title, style = MaterialTheme.typography.bodyLarge,
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 14.dp)
    )
}

@Composable
private fun SliderRow(title: String, valueText: String, value: Float, min: Float, max: Float, steps: Int, onChange: (Float) -> Unit) {
    var local by remember(value) { mutableFloatStateOf(value) }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        Row {
            Text(title, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            Text(valueText, style = MaterialTheme.typography.bodyMedium)
        }
        Slider(value = local, onValueChange = { local = it }, onValueChangeFinished = { onChange(local) },
            valueRange = min..max, steps = steps)
    }
}

@Composable
private fun <T> ChoiceRow(title: String, options: List<Pair<T, String>>, selected: T, onSelect: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val label = options.firstOrNull { it.first == selected }?.second ?: selected.toString()
    Column(Modifier.fillMaxWidth().clickable { open = true }.padding(horizontal = 16.dp, vertical = 10.dp)) {
        Text(title, style = MaterialTheme.typography.bodyLarge)
        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
    }
    if (open) {
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text(title) },
            text = {
                Column {
                    options.forEach { (v, l) ->
                        Row(
                            Modifier.fillMaxWidth().selectable(selected = v == selected, onClick = { onSelect(v); open = false })
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(selected = v == selected, onClick = { onSelect(v); open = false })
                            Text(l)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { open = false }) { Text("Close") } }
        )
    }
}

@Composable
private fun FolderRow(current: String, onChange: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    var text by remember(current) { mutableStateOf(current) }
    Column(Modifier.fillMaxWidth().clickable { open = true }.padding(horizontal = 16.dp, vertical = 10.dp)) {
        Text("Gallery folder", style = MaterialTheme.typography.bodyLarge)
        Text("Internal storage / $current", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
    }
    if (open) {
        val valid = SettingsRepository.isValidFolder(text)
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text("Gallery folder") },
            text = {
                Column {
                    listOf("DCIM/Sphere360", "DCIM/Camera", "Pictures/Sphere360", "Pictures/Panoramas").forEach { p ->
                        Row(
                            Modifier.fillMaxWidth().selectable(selected = text == p, onClick = { text = p }).padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(selected = text == p, onClick = { text = p })
                            Text(p)
                        }
                    }
                    HorizontalDivider(Modifier.padding(vertical = 8.dp))
                    OutlinedTextField(
                        value = text, onValueChange = { text = it }, singleLine = true,
                        label = { Text("Custom (DCIM/… or Pictures/…)") }, isError = !valid
                    )
                    Text(
                        "Tip: DCIM/Camera is backed up by Google Photos by default.",
                        style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp)
                    )
                }
            },
            confirmButton = {
                TextButton(enabled = valid, onClick = { onChange(text.trim().trim('/')); open = false }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { open = false }) { Text("Cancel") } }
        )
    }
}
