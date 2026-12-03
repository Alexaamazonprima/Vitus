package dev.sphere360.app

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import dev.sphere360.app.capture.CaptureMode
import dev.sphere360.app.data.PanoStore
import dev.sphere360.app.data.SessionStore
import dev.sphere360.app.data.SettingsRepository
import dev.sphere360.app.flavor.Flavor
import dev.sphere360.app.export.Exporter
import dev.sphere360.app.processing.ProcessingBus
import dev.sphere360.app.processing.ProcessingService
import dev.sphere360.app.ui.CaptureCompleteScreen
import dev.sphere360.app.ui.CaptureScreen
import dev.sphere360.app.ui.GalleryScreen
import dev.sphere360.app.ui.HomeScreen
import dev.sphere360.app.ui.PermissionCheck
import dev.sphere360.app.ui.PermissionScreen
import dev.sphere360.app.ui.ProcessingScreen
import dev.sphere360.app.ui.SettingsScreen
import dev.sphere360.app.ui.SphereTheme
import dev.sphere360.app.ui.ViewerScreen
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

class MainActivity : ComponentActivity() {
    /** Gallery navigation requested by a notification tap (pano id to highlight, "" = none). */
    private val galleryRequest = MutableStateFlow<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleIntent(intent)
        setContent {
            SphereTheme {
                Surface {
                    AppNav(galleryRequest) { galleryRequest.value = null }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(i: Intent?) {
        if (i == null) return
        i.getStringExtra(EXTRA_UPLOAD_PHOTOS)?.let { id ->
            i.removeExtra(EXTRA_UPLOAD_PHOTOS)
            val p = PanoStore.load(this, id)
            if (p != null && !Exporter.uploadToGooglePhotos(this, p)) {
                Toast.makeText(this, "Google Photos is not installed", Toast.LENGTH_SHORT).show()
            }
        }
        if (i.getBooleanExtra(EXTRA_OPEN_GALLERY, false)) {
            galleryRequest.value = i.getStringExtra(EXTRA_HIGHLIGHT) ?: ""
            i.removeExtra(EXTRA_OPEN_GALLERY)
        }
    }

    companion object {
        const val EXTRA_OPEN_GALLERY = "open_gallery"
        const val EXTRA_HIGHLIGHT = "highlight"
        const val EXTRA_UPLOAD_PHOTOS = "upload_photos"
    }
}

@Composable
private fun AppNav(galleryRequest: StateFlow<String?>, consumeGalleryRequest: () -> Unit) {
    val ctx = LocalContext.current
    val nav = rememberNavController()
    val start = remember { if (PermissionCheck.allGranted(ctx)) "home" else "permissions" }
    val backStack by nav.currentBackStackEntryAsState()
    val route = backStack?.destination?.route

    // Notification tap -> gallery
    val req by galleryRequest.collectAsState()
    LaunchedEffect(req, route) {
        val r = req ?: return@LaunchedEffect
        if (route == null || route == "permissions") return@LaunchedEffect
        nav.navigate("gallery?highlight=$r") {
            popUpTo("home")
            launchSingleTop = true
        }
        consumeGalleryRequest()
    }

    // If a required permission was revoked while the app was in the background, show the gate again.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, route) {
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_RESUME && route != null && route != "permissions" &&
                !route.startsWith("capture") && !PermissionCheck.allGranted(ctx)
            ) nav.navigate("permissions")
        }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs) }
    }

    // In-app pop-up when a sphere finishes while the user is somewhere else in the app.
    var ready by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { ProcessingBus.finished.collect { ready = it } }
    val readyId = ready
    if (readyId != null && route != null && !route.startsWith("processing") && !route.startsWith("viewer")) {
        val fun_ = SettingsRepository.get(ctx).current.flavorText
        AlertDialog(
            onDismissRequest = { ready = null },
            title = { Text(if (fun_) Flavor.DONE_TITLE else "Your 360° photo is ready") },
            text = { Text(if (fun_) Flavor.DONE_TEXT else "Stitching has finished.") },
            confirmButton = {
                TextButton(onClick = {
                    ready = null
                    nav.navigate("gallery?highlight=$readyId") { popUpTo("home"); launchSingleTop = true }
                }) { Text("Open gallery") }
            },
            dismissButton = { TextButton(onClick = { ready = null }) { Text("Later") } }
        )
    }

    NavHost(navController = nav, startDestination = start) {
        composable("permissions") {
            PermissionScreen(onAllGranted = {
                if (!nav.popBackStack()) {
                    nav.navigate("home") { popUpTo("permissions") { inclusive = true } }
                }
            })
        }
        composable("home") {
            HomeScreen(
                onCapture = { m -> nav.navigate("capture/${m.name}") },
                onGallery = { nav.navigate("gallery") },
                onSettings = { nav.navigate("settings") },
                onOpenProcessing = { id -> nav.navigate("processing/$id") },
            )
        }
        composable("settings") {
            SettingsScreen(onBack = { nav.popBackStack() }, onShowPermissions = { nav.navigate("permissions") })
        }
        composable("capture/{mode}") { e ->
            val mode = runCatching { CaptureMode.valueOf(e.arguments?.getString("mode") ?: "") }.getOrDefault(CaptureMode.PORTRAIT)
            CaptureScreen(
                mode = mode,
                // nothing starts automatically: the next screen lets the user choose
                onFinished = { id -> nav.navigate("captured/$id") { popUpTo("home") } },
                onCancel = { nav.popBackStack() },
            )
        }
        composable("captured/{id}") { e ->
            val id = e.arguments?.getString("id") ?: ""
            fun home() { if (!nav.popBackStack("home", false)) nav.navigate("home") }
            CaptureCompleteScreen(
                sessionId = id,
                onStitchNow = {
                    ProcessingService.enqueue(ctx, id)
                    nav.navigate("processing/$id") { popUpTo("home") }
                },
                onStitchBackground = {
                    if (ProcessingService.enqueue(ctx, id)) {
                        val fun_ = SettingsRepository.get(ctx).current.flavorText
                        Toast.makeText(
                            ctx, if (fun_) Flavor.BACKGROUND_TOAST else "Stitching in the background – you'll get a notification",
                            Toast.LENGTH_LONG
                        ).show()
                        home()
                    } else {
                        nav.navigate("processing/$id") { popUpTo("home") } // shows the error and "Try again"
                    }
                },
                onLater = { home() },
                onDiscard = { SessionStore.delete(ctx, id); home() },
            )
        }
        composable("processing/{id}") { e ->
            val id = e.arguments?.getString("id") ?: ""
            ProcessingScreen(
                sessionId = id,
                onBackground = { if (!nav.popBackStack("home", false)) nav.navigate("home") },
                onOpen = { pid -> nav.navigate("viewer/$pid") { popUpTo("home") } },
            )
        }
        composable(
            "gallery?highlight={highlight}",
            arguments = listOf(navArgument("highlight") { type = NavType.StringType; nullable = true; defaultValue = null })
        ) { e ->
            GalleryScreen(
                highlight = e.arguments?.getString("highlight")?.takeIf { it.isNotEmpty() },
                onBack = { if (!nav.popBackStack()) nav.navigate("home") },
                onOpen = { id -> nav.navigate("viewer/$id") },
            )
        }
        composable("viewer/{id}") { e ->
            ViewerScreen(panoId = e.arguments?.getString("id") ?: "", onBack = { nav.popBackStack() })
        }
    }
}
