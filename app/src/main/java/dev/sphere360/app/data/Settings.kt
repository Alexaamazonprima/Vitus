package dev.sphere360.app.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * AUTO   – every photo is metered on its own; slowest shutter 1/100 s, ISO as low as possible.
 * LIMITS – same, but the user sets the slowest shutter speed and the highest ISO.
 * MANUAL – one fixed ISO + shutter for every photo.
 */
enum class ExposureMode { AUTO, LIMITS, MANUAL }

/** AUTO_EACH – autofocus before every photo. The other two use one fixed focus distance. */
enum class FocusMode { AUTO_EACH, HYPERFOCAL, INFINITY }

/** Discrete stops used by the settings sliders. */
object ExposureStops {
    val shutterNs: List<Long> = listOf(
        66_666_667L, 50_000_000L, 40_000_000L, 33_333_333L, 25_000_000L, 20_000_000L, 16_666_667L, 12_500_000L,
        10_000_000L, 8_000_000L, 6_250_000L, 5_000_000L, 4_000_000L, 3_125_000L, 2_500_000L, 2_000_000L,
        1_562_500L, 1_250_000L, 1_000_000L, 500_000L, 250_000L,
    )
    val iso: List<Int> = listOf(50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000, 1250, 1600, 2000, 2500, 3200, 6400)

    fun shutterLabel(ns: Long): String {
        val s = ns / 1e9
        return if (s >= 0.3) "%.1f s".format(s) else "1/${Math.round(1.0 / s)} s"
    }

    fun nearestShutterIndex(ns: Long) = shutterNs.indices.minBy { kotlin.math.abs(shutterNs[it] - ns) }
    fun nearestIsoIndex(v: Int) = iso.indices.minBy { kotlin.math.abs(iso[it] - v) }
}
enum class ResolutionMode { BINNED, FULL }

data class AppSettings(
    val exposureMode: ExposureMode = ExposureMode.AUTO,
    /** LIMITS mode: slowest allowed shutter (1/100 s default, also flicker-free under 50 Hz mains lighting). */
    val maxExposureNs: Long = 10_000_000L,
    /** LIMITS mode: highest allowed ISO. */
    val maxIso: Int = 800,
    val manualExposureNs: Long = 10_000_000L,
    val manualIso: Int = 100,
    val evCompensation: Float = 0f,
    val focusMode: FocusMode = FocusMode.AUTO_EACH,
    /** Fraction of every frame shared with its neighbours. */
    val overlap: Float = 0.30f,
    val captureNadir: Boolean = true,
    val resolutionMode: ResolutionMode = ResolutionMode.BINNED,
    val outputWidth: Int = 8192,
    val jpegQuality: Int = 95,
    /** MediaStore relative path, must start with DCIM/ or Pictures/. */
    val saveFolder: String = "DCIM/Sphere360",
    val autoSaveToGallery: Boolean = false,
    val autoGooglePhotos: Boolean = false,
    val keepSourceFrames: Boolean = false,
    val shutterSound: Boolean = true,
    /** Max angular distance (degrees) between the aim point and a target for the auto shot. */
    val aimTolerance: Float = 2.0f,
    val tutorialSeen: Boolean = false,
    val xiaomiConfirmed: Boolean = false,
    /** Anime easter-egg text in the UI (never affects the photo). */
    val flavorText: Boolean = true,
)

class SettingsRepository private constructor(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val state = MutableStateFlow(load())
    val flow: StateFlow<AppSettings> = state
    val current: AppSettings get() = state.value

    @Synchronized
    fun update(transform: (AppSettings) -> AppSettings) {
        val next = transform(state.value)
        save(next)
        state.value = next
    }

    private inline fun <reified T : Enum<T>> enumPref(key: String, def: T): T =
        runCatching { enumValueOf<T>(prefs.getString(key, def.name)!!) }.getOrDefault(def)

    private fun load(): AppSettings {
        // v1.1: easter eggs are on by default – switch them on once after updating (still switchable off).
        if (!prefs.getBoolean("flavorDefaultV2", false)) {
            prefs.edit().putBoolean("flavorText", true).putBoolean("flavorDefaultV2", true).apply()
        }
        val d = AppSettings()
        return AppSettings(
            exposureMode = enumPref("exposureMode", d.exposureMode),
            maxExposureNs = prefs.getLong("maxExposureNs", d.maxExposureNs),
            maxIso = prefs.getInt("maxIso", d.maxIso),
            manualExposureNs = prefs.getLong("manualExposureNs", d.manualExposureNs),
            manualIso = prefs.getInt("manualIso", d.manualIso),
            evCompensation = prefs.getFloat("evCompensation", d.evCompensation),
            focusMode = enumPref("focusMode", d.focusMode),
            overlap = prefs.getFloat("overlap", d.overlap),
            captureNadir = prefs.getBoolean("captureNadir", d.captureNadir),
            resolutionMode = enumPref("resolutionMode", d.resolutionMode),
            outputWidth = prefs.getInt("outputWidth", d.outputWidth),
            jpegQuality = prefs.getInt("jpegQuality", d.jpegQuality),
            saveFolder = prefs.getString("saveFolder", d.saveFolder) ?: d.saveFolder,
            autoSaveToGallery = prefs.getBoolean("autoSaveToGallery", d.autoSaveToGallery),
            autoGooglePhotos = prefs.getBoolean("autoGooglePhotos", d.autoGooglePhotos),
            keepSourceFrames = prefs.getBoolean("keepSourceFrames", d.keepSourceFrames),
            shutterSound = prefs.getBoolean("shutterSound", d.shutterSound),
            aimTolerance = prefs.getFloat("aimTolerance", d.aimTolerance),
            tutorialSeen = prefs.getBoolean("tutorialSeen", d.tutorialSeen),
            xiaomiConfirmed = prefs.getBoolean("xiaomiConfirmed", d.xiaomiConfirmed),
            flavorText = prefs.getBoolean("flavorText", d.flavorText),
        )
    }

    private fun save(s: AppSettings) {
        prefs.edit()
            .putString("exposureMode", s.exposureMode.name)
            .putLong("maxExposureNs", s.maxExposureNs)
            .putInt("maxIso", s.maxIso)
            .putLong("manualExposureNs", s.manualExposureNs)
            .putInt("manualIso", s.manualIso)
            .putFloat("evCompensation", s.evCompensation)
            .putString("focusMode", s.focusMode.name)
            .putFloat("overlap", s.overlap)
            .putBoolean("captureNadir", s.captureNadir)
            .putString("resolutionMode", s.resolutionMode.name)
            .putInt("outputWidth", s.outputWidth)
            .putInt("jpegQuality", s.jpegQuality)
            .putString("saveFolder", s.saveFolder)
            .putBoolean("autoSaveToGallery", s.autoSaveToGallery)
            .putBoolean("autoGooglePhotos", s.autoGooglePhotos)
            .putBoolean("keepSourceFrames", s.keepSourceFrames)
            .putBoolean("shutterSound", s.shutterSound)
            .putFloat("aimTolerance", s.aimTolerance)
            .putBoolean("tutorialSeen", s.tutorialSeen)
            .putBoolean("xiaomiConfirmed", s.xiaomiConfirmed)
            .putBoolean("flavorText", s.flavorText)
            .apply()
    }

    companion object {
        @Volatile private var instance: SettingsRepository? = null
        fun get(ctx: Context): SettingsRepository =
            instance ?: synchronized(this) {
                instance ?: SettingsRepository(ctx.applicationContext).also { instance = it }
            }

        fun isValidFolder(path: String): Boolean {
            val p = path.trim().trim('/')
            return (p.startsWith("DCIM/") || p.startsWith("Pictures/") || p == "DCIM" || p == "Pictures") &&
                !p.contains("..") && p.all { it.isLetterOrDigit() || it in "/_- ." }
        }
    }
}
