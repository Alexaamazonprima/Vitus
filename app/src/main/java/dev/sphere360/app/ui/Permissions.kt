package dev.sphere360.app.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.runtime.collectAsState
import dev.sphere360.app.data.DeviceProfile
import dev.sphere360.app.data.SettingsRepository
import dev.sphere360.app.flavor.Flavor

object PermissionCheck {
    fun camera(ctx: Context) =
        ctx.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    fun notifications(ctx: Context) = Build.VERSION.SDK_INT < 33 ||
        ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    fun batteryUnrestricted(ctx: Context): Boolean =
        ctx.getSystemService(PowerManager::class.java)!!.isIgnoringBatteryOptimizations(ctx.packageName)

    fun backgroundRestricted(ctx: Context): Boolean =
        ctx.getSystemService(ActivityManager::class.java)!!.isBackgroundRestricted

    fun allGranted(ctx: Context): Boolean {
        val s = SettingsRepository.get(ctx).current
        return camera(ctx) && notifications(ctx) && batteryUnrestricted(ctx) && !backgroundRestricted(ctx) &&
            (!DeviceProfile.isXiaomiFamily || s.xiaomiConfirmed)
    }

    @SuppressLint("BatteryLife")
    fun requestBatteryExemption(ctx: Context) {
        val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}"))
        if (!tryStart(ctx, i)) tryStart(ctx, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
    }

    fun openAppDetails(ctx: Context) {
        tryStart(ctx, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}")))
    }

    /** HyperOS / MIUI "Autostart" list. Component names differ between versions, so several are tried. */
    fun openXiaomiAutostart(ctx: Context) {
        val candidates = listOf(
            Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")),
            Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.powercenter.PowerSettings")),
        )
        if (candidates.none { tryStart(ctx, it) }) openAppDetails(ctx)
    }

    /** HyperOS / MIUI per-app battery saver page, where "No restrictions" is selected. */
    fun openXiaomiBatterySaver(ctx: Context) {
        val label = ctx.applicationInfo.loadLabel(ctx.packageManager).toString()
        val candidates = listOf(
            Intent("miui.intent.action.HIDDEN_APPS_CONFIG_ACTIVITY")
                .putExtra("package_name", ctx.packageName).putExtra("package_label", label),
            Intent().setComponent(ComponentName("com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"))
                .putExtra("package_name", ctx.packageName).putExtra("package_label", label),
        )
        if (candidates.none { tryStart(ctx, it) }) openAppDetails(ctx)
    }

    private fun tryStart(ctx: Context, i: Intent): Boolean = try {
        if (ctx !is android.app.Activity) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(i)
        true
    } catch (e: Exception) {
        false
    }
}

/**
 * First-run gate: camera + notifications, and – because stitching runs in the background for up to a few
 * minutes – the app must be exempt from battery optimisation with no background restriction. On Xiaomi,
 * HyperOS has its own "Autostart" and per-app "Battery saver" switches that cannot be read by apps, so the
 * user confirms them with a checkbox.
 */
@Composable
fun PermissionScreen(onAllGranted: () -> Unit) {
    val ctx = LocalContext.current
    val settingsRepo = remember { SettingsRepository.get(ctx) }
    val settings by settingsRepo.flow.collectAsState()
    var tick by remember { mutableIntStateOf(0) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val obs = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) tick++ }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs) }
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { tick++ }

    // re-read on every resume
    val cam = remember(tick) { PermissionCheck.camera(ctx) }
    val notif = remember(tick) { PermissionCheck.notifications(ctx) }
    val battery = remember(tick) { PermissionCheck.batteryUnrestricted(ctx) }
    val bgRestricted = remember(tick) { PermissionCheck.backgroundRestricted(ctx) }
    val xiaomi = DeviceProfile.isXiaomiFamily
    val allOk = cam && notif && battery && !bgRestricted && (!xiaomi || settings.xiaomiConfirmed)

    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text("Before you start", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        if (settings.flavorText) {
            Text(Flavor.PERMISSIONS_SUBTITLE, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        }
        Text(
            "Sphere 360 needs these so it can shoot with the main camera and keep stitching in the background " +
                "while you use your phone for something else.",
            style = MaterialTheme.typography.bodyMedium
        )
        PermRow("Camera", "Takes the photos for the sphere.", cam) {
            launcher.launch(arrayOf(Manifest.permission.CAMERA))
        }
        if (Build.VERSION.SDK_INT >= 33) {
            PermRow("Notifications", "Shows stitching progress and tells you when the photo is ready.", notif) {
                launcher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
            }
        }
        PermRow(
            "Battery: unrestricted", "Stops Android from pausing the stitcher (it can take a few minutes).", battery
        ) { PermissionCheck.requestBatteryExemption(ctx) }
        if (bgRestricted) {
            PermRow("Background activity", "Background usage is restricted for this app. Set battery usage to \"Unrestricted\".", false) {
                PermissionCheck.openAppDetails(ctx)
            }
        }
        if (xiaomi) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Xiaomi / HyperOS", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        "HyperOS kills background work on its own unless you also allow it here:\n" +
                            "1. Autostart → enable Sphere 360\n" +
                            "2. Battery saver → \"No restrictions\"",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(onClick = { PermissionCheck.openXiaomiAutostart(ctx) }) { Text("Autostart") }
                        OutlinedButton(onClick = { PermissionCheck.openXiaomiBatterySaver(ctx) }) { Text("Battery saver") }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = settings.xiaomiConfirmed,
                            onCheckedChange = { v -> settingsRepo.update { it.copy(xiaomiConfirmed = v) } }
                        )
                        Text("I enabled Autostart and set \"No restrictions\"")
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Button(onClick = onAllGranted, enabled = allOk, modifier = Modifier.fillMaxWidth().height(52.dp)) {
            Text(if (allOk) "Continue" else "Grant everything above to continue")
        }
    }
}

@Composable
private fun PermRow(title: String, desc: String, granted: Boolean, onGrant: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(
                if (granted) Icons.Filled.CheckCircle else Icons.Filled.Warning, null,
                tint = if (granted) Color(0xFF6BD68A) else Color(0xFFFFC067)
            )
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(desc, style = MaterialTheme.typography.bodySmall)
            }
            if (!granted) {
                Spacer(Modifier.width(8.dp))
                Button(onClick = onGrant) { Text("Allow") }
            }
        }
    }
}
