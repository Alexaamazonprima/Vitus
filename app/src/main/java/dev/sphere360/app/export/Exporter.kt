package dev.sphere360.app.export

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import androidx.core.content.FileProvider
import dev.sphere360.app.data.PanoInfo
import dev.sphere360.app.data.PanoStore
import dev.sphere360.app.data.SettingsRepository
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Getting the finished sphere out of the app. The JPEG already carries Photo Sphere XMP, so every copy
 * (device gallery, Google Photos, a shared file) is recognised as a 360° photo by viewers that support it.
 */
object Exporter {
    const val GOOGLE_PHOTOS = "com.google.android.apps.photos"

    /** Copies the panorama into the shared gallery (MediaStore). Returns the content Uri. Call off the main thread. */
    fun saveToGallery(ctx: Context, pano: PanoInfo, folderIn: String): Uri {
        pano.galleryUri?.let { existing ->
            val uri = Uri.parse(existing)
            val stillThere = runCatching {
                ctx.contentResolver.query(uri, arrayOf(MediaStore.Images.Media._ID), null, null, null)?.use { it.count > 0 }
            }.getOrNull() == true
            if (stillThere) return uri
        }
        val folder = folderIn.trim().trim('/').let { if (SettingsRepository.isValidFolder(it)) it else "DCIM/Sphere360" }
        val name = "PANO_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(pano.createdAt)) + ".jpg"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "$folder/")
            put(MediaStore.Images.Media.DATE_TAKEN, pano.createdAt)
            put(MediaStore.Images.Media.WIDTH, pano.width)
            put(MediaStore.Images.Media.HEIGHT, pano.height)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val resolver = ctx.contentResolver
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = resolver.insert(collection, values) ?: error("Gallery refused the file")
        try {
            resolver.openOutputStream(uri)?.use { out ->
                PanoStore.panoFile(ctx, pano.id).inputStream().use { it.copyTo(out, 1 shl 16) }
            } ?: error("Cannot write to gallery")
            val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        PanoStore.setGalleryUri(ctx, pano.id, uri.toString())
        return uri
    }

    fun fileUri(ctx: Context, pano: PanoInfo): Uri =
        FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", PanoStore.panoFile(ctx, pano.id))

    fun isGooglePhotosInstalled(ctx: Context): Boolean =
        runCatching { ctx.packageManager.getPackageInfo(GOOGLE_PHOTOS, 0); true }.getOrDefault(false)

    /**
     * Hands the original file to Google Photos' "Upload to Photos" target. Google offers no silent upload
     * API for third-party apps without a Google Cloud OAuth project, so the user confirms the upload in Photos.
     * Must be called from an Activity context.
     */
    fun uploadToGooglePhotos(ctx: Context, pano: PanoInfo): Boolean {
        val uri = pano.galleryUri?.let { Uri.parse(it) } ?: fileUri(ctx, pano)
        val i = Intent(Intent.ACTION_SEND).apply {
            type = "image/jpeg"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri("", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            setPackage(GOOGLE_PHOTOS)
        }
        return try {
            ctx.startActivity(i)
            true
        } catch (e: ActivityNotFoundException) {
            false
        }
    }

    fun share(ctx: Context, pano: PanoInfo) {
        val uri = fileUri(ctx, pano)
        val i = Intent(Intent.ACTION_SEND).apply {
            type = "image/jpeg"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_TEXT, "360° photo")
            clipData = ClipData.newRawUri("", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        ctx.startActivity(Intent.createChooser(i, "Share 360° photo"))
    }
}
