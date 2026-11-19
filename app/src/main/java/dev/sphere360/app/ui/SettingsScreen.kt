package dev.sphere360.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.sphere360.app.capture.CameraController
import dev.sphere360.app.data.AppSettings
import dev.sphere360.app.data.DeviceProfile
import dev.sphere360.app.data.ExposureMode
import dev.sphere360.app.data.FocusMode
import dev.sphere360.app.data.ResolutionMode
import dev.sphere360.app.data.SettingsRepository
import dev.sphere360.app.flavor.Flavor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

private val SHUTTERS = listOf(
    10_000_000L to "1/100 s (recommended, flicker-free at 50 Hz)",
    8_000_000L to "1/125 s",
    6_250_000L to "1/160 s",
    5_000_000L to "1/200 s",
    4_000_000L to "1/250 s",
    2_000_000L to "1/500 s",
    1_000_000L to "1/1000 s",
)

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
            ChoiceRow(
                "Exposure mode",
                listOf(ExposureMode.AUTO_LOW_ISO to "Auto – lowest ISO", ExposureMode.MANUAL to "Manual ISO & shutter"),
                s.exposureMode
            ) { v -> upd { it.copy(exposureMode = v) } }
            if (s.exposureMode == ExposureMode.AUTO_LOW_ISO) {
                ChoiceRow("Slowest shutter allowed", SHUTTERS, s.maxExposureNs) { v -> upd { it.copy(maxExposureNs = v) } }
                SliderRow(
                    "Exposure compensation", "%+.1f EV".format(s.evCompensation), s.evCompensation, -2f, 2f, 11
                ) { v -> upd { it.copy(evCompensation = (v * 3).roundToInt() / 3f) } }
            } else {
                ChoiceRow("Shutter", SHUTTERS, s.manualExposureNs) { v -> upd { it.copy(manualExposureNs = v) } }
                ChoiceRow(
                    "ISO", listOf(50, 64, 80, 100, 125, 160, 200, 320, 400, 640, 800, 1600, 3200).map { it to "ISO $it" },
                    s.manualIso
                ) { v -> upd { it.copy(manualIso = v) } }
            }
            ChoiceRow(
                "Focus",
                listOf(
                    FocusMode.AUTO_LOCK to "Autofocus once, then lock",
                    FocusMode.HYPERFOCAL to "Hyperfocal (sharp from ~2 m to ∞)",
                    FocusMode.INFINITY to "Infinity (landscapes)",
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
