package dev.sphere360.app.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.sphere360.app.data.PanoInfo
import dev.sphere360.app.data.PanoStore
import dev.sphere360.app.data.SettingsRepository
import dev.sphere360.app.export.Exporter
import dev.sphere360.app.flavor.Flavor
import dev.sphere360.app.viewer.PanoramaView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun ViewerScreen(panoId: String, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var info by remember { mutableStateOf<PanoInfo?>(null) }
    var bitmap by remember { mutableStateOf<Bitmap?>(null) }
    var menu by remember { mutableStateOf(false) }
    var details by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var glView by remember { mutableStateOf<PanoramaView?>(null) }

    LaunchedEffect(panoId) {
        withContext(Dispatchers.IO) {
            info = PanoStore.load(ctx, panoId)
            bitmap = runCatching {
                BitmapFactory.decodeFile(
                    PanoStore.panoFile(ctx, panoId).path,
                    BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
                )
            }.getOrNull()
        }
    }
    LaunchedEffect(bitmap, glView) {
        val b = bitmap
        val v = glView
        if (b != null && v != null) v.setImage(b)
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, glView) {
        val v = glView
        val obs = LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_RESUME -> v?.onResume()
                Lifecycle.Event.ON_PAUSE -> v?.onPause()
                else -> Unit
            }
        }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs) }
    }

    fun toast(s: String) = Toast.makeText(ctx, s, Toast.LENGTH_SHORT).show()

    fun saveGallery(thenPhotos: Boolean) {
        val p = info ?: return
        scope.launch {
            val folder = SettingsRepository.get(ctx).current.saveFolder
            val ok = withContext(Dispatchers.IO) { runCatching { Exporter.saveToGallery(ctx, p, folder) } }
            if (ok.isSuccess) {
                info = PanoStore.load(ctx, p.id)
                if (thenPhotos) {
                    val updated = info ?: p
                    if (!Exporter.uploadToGooglePhotos(ctx, updated)) toast("Saved to gallery. Google Photos is not installed.")
                } else toast("Saved as 360° photo to $folder")
            } else toast("Could not save: ${ok.exceptionOrNull()?.message}")
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = { c -> PanoramaView(c).also { glView = it } },
            modifier = Modifier.fillMaxSize()
        )
        if (bitmap == null) {
            CircularProgressIndicator(Modifier.align(Alignment.Center))
        }
        Row(
            Modifier.fillMaxWidth()
                .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.6f), Color.Transparent)))
                .safeDrawingPadding()
                .padding(4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Color.White) }
            Text("360° photo", color = Color.White, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "More", tint = Color.White) }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Save to device gallery") }, onClick = { menu = false; saveGallery(false) })
                    DropdownMenuItem(text = { Text("Upload to Google Photos") }, onClick = {
                        menu = false
                        val p = info
                        if (p != null && !Exporter.uploadToGooglePhotos(ctx, p)) toast("Google Photos is not installed")
                    })
                    DropdownMenuItem(text = { Text("Save to gallery + Google Photos") }, onClick = { menu = false; saveGallery(true) })
                    HorizontalDivider()
                    DropdownMenuItem(text = { Text("Send / share…") }, onClick = {
                        menu = false
                        info?.let { Exporter.share(ctx, it) }
                    })
                    DropdownMenuItem(text = { Text("Details") }, onClick = { menu = false; details = true })
                    DropdownMenuItem(text = { Text("Delete") }, onClick = { menu = false; confirmDelete = true })
                }
            }
        }
    }

    if (details) {
        AlertDialog(
            onDismissRequest = { details = false },
            title = { Text("Details") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(info?.report ?: "", fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                }
            },
            confirmButton = { TextButton(onClick = { details = false }) { Text("Close") } }
        )
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete this 360° photo?") },
            text = {
                Text(
                    if (SettingsRepository.get(ctx).current.flavorText) Flavor.DELETE_TEXT
                    else "It is removed from the app. Copies already saved to your gallery or Google Photos stay."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    PanoStore.delete(ctx, panoId)
                    onBack()
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } }
        )
    }
}
