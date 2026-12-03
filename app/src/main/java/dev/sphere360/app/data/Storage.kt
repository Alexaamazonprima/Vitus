package dev.sphere360.app.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** One captured source photo with the device orientation (world <- device) at the moment of exposure. */
data class FrameMeta(
    val file: String,
    val target: Int,
    val qw: Double, val qx: Double, val qy: Double, val qz: Double,
    val exposureNs: Long,
    val iso: Int,
    val timestampNs: Long,
    /** Lens focus distance (diopters) – used to model focus breathing per frame. */
    val focusDiopters: Float = 0f,
)

data class SessionData(
    val id: String,
    val createdAt: Long,
    val mode: String,
    /** Clockwise rotation of the stored JPEG pixels relative to the device's natural (portrait) orientation. */
    val sensorOrientation: Int,
    val imageWidth: Int,
    val imageHeight: Int,
    /** Focal length in pixels of the stored JPEG. */
    val fx: Double,
    val cx: Double,
    val cy: Double,
    val k1: Double,
    val k2: Double,
    /** Physical focal length (mm), 0 if unknown. */
    val focalMm: Double = 0.0,
    /** Compass heading (degrees, magnetic) of the first frame's optical axis, if a magnetometer was available. */
    val headingDeg: Double?,
    val deviceModel: String,
    val frames: List<FrameMeta>,
    val status: String,
    val panoId: String?,
    val error: String? = null,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id); put("createdAt", createdAt); put("mode", mode)
        put("sensorOrientation", sensorOrientation)
        put("imageWidth", imageWidth); put("imageHeight", imageHeight)
        put("fx", fx); put("cx", cx); put("cy", cy); put("k1", k1); put("k2", k2); put("focalMm", focalMm)
        if (headingDeg != null) put("headingDeg", headingDeg)
        put("deviceModel", deviceModel)
        put("status", status)
        if (panoId != null) put("panoId", panoId)
        if (error != null) put("error", error)
        put("frames", JSONArray().apply {
            frames.forEach { f ->
                put(JSONObject().apply {
                    put("file", f.file); put("target", f.target)
                    put("qw", f.qw); put("qx", f.qx); put("qy", f.qy); put("qz", f.qz)
                    put("exposureNs", f.exposureNs); put("iso", f.iso); put("timestampNs", f.timestampNs)
                    put("focus", f.focusDiopters.toDouble())
                })
            }
        })
    }

    companion object {
        fun fromJson(o: JSONObject): SessionData {
            val fa = o.getJSONArray("frames")
            val frames = (0 until fa.length()).map { i ->
                val f = fa.getJSONObject(i)
                FrameMeta(
                    f.getString("file"), f.getInt("target"),
                    f.getDouble("qw"), f.getDouble("qx"), f.getDouble("qy"), f.getDouble("qz"),
                    f.getLong("exposureNs"), f.getInt("iso"), f.getLong("timestampNs"),
                    f.optDouble("focus", 0.0).toFloat()
                )
            }
            return SessionData(
                id = o.getString("id"),
                createdAt = o.getLong("createdAt"),
                mode = o.getString("mode"),
                sensorOrientation = o.getInt("sensorOrientation"),
                imageWidth = o.getInt("imageWidth"),
                imageHeight = o.getInt("imageHeight"),
                fx = o.getDouble("fx"), cx = o.getDouble("cx"), cy = o.getDouble("cy"),
                k1 = o.getDouble("k1"), k2 = o.getDouble("k2"),
                focalMm = o.optDouble("focalMm", 0.0),
                headingDeg = if (o.has("headingDeg")) o.getDouble("headingDeg") else null,
                deviceModel = o.optString("deviceModel", ""),
                frames = frames,
                status = o.getString("status"),
                panoId = if (o.has("panoId")) o.getString("panoId") else null,
                error = if (o.has("error")) o.getString("error") else null,
            )
        }
    }
}

object SessionStore {
    const val STATUS_CAPTURED = "captured"
    const val STATUS_PROCESSING = "processing"
    const val STATUS_DONE = "done"
    const val STATUS_FAILED = "failed"

    fun root(ctx: Context) = File(ctx.filesDir, "sessions").apply { mkdirs() }
    fun dir(ctx: Context, id: String) = File(root(ctx), id).apply { mkdirs() }

    fun newId(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + "_" +
            (System.nanoTime() % 1000).toString().padStart(3, '0')

    @Synchronized
    fun save(ctx: Context, s: SessionData) {
        val f = File(dir(ctx, s.id), "session.json")
        val tmp = File(f.parentFile, "session.json.tmp")
        tmp.writeText(s.toJson().toString(1))
        tmp.renameTo(f)
    }

    fun load(ctx: Context, id: String): SessionData? = runCatching {
        SessionData.fromJson(JSONObject(File(File(root(ctx), id), "session.json").readText()))
    }.getOrNull()

    fun listAll(ctx: Context): List<SessionData> =
        root(ctx).listFiles()?.filter { it.isDirectory }?.mapNotNull { load(ctx, it.name) }
            ?.sortedByDescending { it.createdAt } ?: emptyList()

    /** Sessions that were captured but never finished stitching (e.g. app was killed). */
    fun listPending(ctx: Context): List<SessionData> =
        listAll(ctx).filter { it.status != STATUS_DONE && it.frames.size >= 4 }

    fun setStatus(ctx: Context, id: String, status: String, panoId: String? = null, error: String? = null) {
        val s = load(ctx, id) ?: return
        save(ctx, s.copy(status = status, panoId = panoId ?: s.panoId, error = error))
    }

    fun deleteFrames(ctx: Context, id: String) {
        File(root(ctx), id).listFiles()?.filter { it.name.endsWith(".jpg") }?.forEach { it.delete() }
    }

    fun delete(ctx: Context, id: String) {
        File(root(ctx), id).deleteRecursively()
    }
}

data class PanoInfo(
    val id: String,
    val createdAt: Long,
    val width: Int,
    val height: Int,
    val frames: Int,
    val mode: String,
    val sessionId: String,
    val galleryUri: String?,
    val report: String,
) {
    fun toJson() = JSONObject().apply {
        put("id", id); put("createdAt", createdAt); put("width", width); put("height", height)
        put("frames", frames); put("mode", mode); put("sessionId", sessionId)
        if (galleryUri != null) put("galleryUri", galleryUri)
        put("report", report)
    }

    companion object {
        fun fromJson(o: JSONObject) = PanoInfo(
            id = o.getString("id"),
            createdAt = o.getLong("createdAt"),
            width = o.getInt("width"),
            height = o.getInt("height"),
            frames = o.optInt("frames"),
            mode = o.optString("mode"),
            sessionId = o.optString("sessionId"),
            galleryUri = if (o.has("galleryUri")) o.getString("galleryUri") else null,
            report = o.optString("report"),
        )
    }
}

object PanoStore {
    fun root(ctx: Context) = File(ctx.filesDir, "panoramas").apply { mkdirs() }
    fun dir(ctx: Context, id: String) = File(root(ctx), id).apply { mkdirs() }
    fun panoFile(ctx: Context, id: String) = File(File(root(ctx), id), "pano.jpg")
    fun thumbFile(ctx: Context, id: String) = File(File(root(ctx), id), "thumb.jpg")

    @Synchronized
    fun save(ctx: Context, p: PanoInfo) {
        File(dir(ctx, p.id), "info.json").writeText(p.toJson().toString(1))
    }

    fun load(ctx: Context, id: String): PanoInfo? = runCatching {
        PanoInfo.fromJson(JSONObject(File(File(root(ctx), id), "info.json").readText()))
    }.getOrNull()

    fun list(ctx: Context): List<PanoInfo> =
        root(ctx).listFiles()?.filter { it.isDirectory }?.mapNotNull { load(ctx, it.name) }
            ?.filter { panoFile(ctx, it.id).exists() }
            ?.sortedByDescending { it.createdAt } ?: emptyList()

    fun setGalleryUri(ctx: Context, id: String, uri: String) {
        val p = load(ctx, id) ?: return
        save(ctx, p.copy(galleryUri = uri))
    }

    fun delete(ctx: Context, id: String) {
        File(root(ctx), id).deleteRecursively()
    }
}
