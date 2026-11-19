package dev.sphere360.app.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.sphere360.app.data.PanoInfo
import dev.sphere360.app.data.PanoStore
import dev.sphere360.app.data.SettingsRepository
import dev.sphere360.app.flavor.Flavor
import dev.sphere360.app.processing.ProcessingBus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GalleryScreen(highlight: String?, onBack: () -> Unit, onOpen: (String) -> Unit) {
    val ctx = LocalContext.current
    val status by ProcessingBus.status.collectAsState()
    var panos by remember { mutableStateOf<List<PanoInfo>?>(null) }
    LaunchedEffect(status?.phase) {
        panos = withContext(Dispatchers.IO) { PanoStore.list(ctx) }
    }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Gallery") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } }
            )
        }
    ) { pad ->
        val list = panos
        if (list != null && list.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(pad), contentAlignment = Alignment.Center) {
                val fun_ = SettingsRepository.get(ctx).current.flavorText
                Text(
                    if (fun_) Flavor.EMPTY_GALLERY else "No 360° photos yet – take one from the home screen.",
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    modifier = Modifier.padding(24.dp)
                )
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(300.dp),
                modifier = Modifier.fillMaxSize().padding(pad),
                contentPadding = PaddingValues(12.dp)
            ) {
                items(list ?: emptyList(), key = { it.id }) { p ->
                    GalleryItem(p, p.id == highlight) { onOpen(p.id) }
                }
            }
        }
    }
}

@Composable
private fun GalleryItem(p: PanoInfo, highlighted: Boolean, onClick: () -> Unit) {
    val ctx = LocalContext.current
    val thumb by produceState<ImageBitmap?>(null, p.id) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val o = BitmapFactory.Options().apply { inSampleSize = 2 }
                BitmapFactory.decodeFile(PanoStore.thumbFile(ctx, p.id).path, o)?.asImageBitmap()
            }.getOrNull()
        }
    }
    Card(
        Modifier.fillMaxWidth().padding(6.dp).clickable(onClick = onClick),
        border = if (highlighted) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null
    ) {
        Column {
            Box(Modifier.fillMaxWidth().aspectRatio(2f).clip(RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp))) {
                thumb?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
            }
            Column(Modifier.padding(12.dp)) {
                Text(
                    (if (highlighted) "NEW · " else "") +
                        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(p.createdAt)),
                    style = MaterialTheme.typography.titleSmall
                )
                Text(
                    "${p.width}×${p.height} · ${p.frames} photos" + if (p.galleryUri != null) " · in device gallery" else "",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
}
