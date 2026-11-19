package dev.sphere360.app.stitch

import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Writes the metadata that makes Google Photos / Street View / other viewers treat the JPEG as a
 * 360° photo sphere (Google "GPano" XMP, equirectangular, full sphere), plus a minimal EXIF block
 * so galleries sort it by capture date.
 */
object JpegMeta {

    fun photoSphereXmp(
        width: Int,
        height: Int,
        sourcePhotos: Int,
        headingDeg: Double?,
        captureMillis: Long,
    ): String {
        val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date(captureMillis))
        val heading = headingDeg?.let { "   <GPano:PoseHeadingDegrees>${"%.1f".format(Locale.US, it)}</GPano:PoseHeadingDegrees>\n" } ?: ""
        return """<?xpacket begin="${'﻿'}" id="W5M0MpCehiHzreSzNTczkc9d"?>
<x:xmpmeta xmlns:x="adobe:ns:meta/" x:xmptk="Sphere360">
 <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
  <rdf:Description rdf:about="" xmlns:GPano="http://ns.google.com/photos/1.0/panorama/">
   <GPano:UsePanoramaViewer>True</GPano:UsePanoramaViewer>
   <GPano:CaptureSoftware>Sphere360</GPano:CaptureSoftware>
   <GPano:StitchingSoftware>Sphere360 on-device stitcher</GPano:StitchingSoftware>
   <GPano:ProjectionType>equirectangular</GPano:ProjectionType>
$heading   <GPano:PosePitchDegrees>0.0</GPano:PosePitchDegrees>
   <GPano:PoseRollDegrees>0.0</GPano:PoseRollDegrees>
   <GPano:InitialViewHeadingDegrees>0</GPano:InitialViewHeadingDegrees>
   <GPano:InitialViewPitchDegrees>0</GPano:InitialViewPitchDegrees>
   <GPano:InitialHorizontalFOVDegrees>75.0</GPano:InitialHorizontalFOVDegrees>
   <GPano:CroppedAreaImageWidthPixels>$width</GPano:CroppedAreaImageWidthPixels>
   <GPano:CroppedAreaImageHeightPixels>$height</GPano:CroppedAreaImageHeightPixels>
   <GPano:FullPanoWidthPixels>$width</GPano:FullPanoWidthPixels>
   <GPano:FullPanoHeightPixels>$height</GPano:FullPanoHeightPixels>
   <GPano:CroppedAreaLeftPixels>0</GPano:CroppedAreaLeftPixels>
   <GPano:CroppedAreaTopPixels>0</GPano:CroppedAreaTopPixels>
   <GPano:SourcePhotosCount>$sourcePhotos</GPano:SourcePhotosCount>
   <GPano:FirstPhotoDate>$iso</GPano:FirstPhotoDate>
   <GPano:LastPhotoDate>$iso</GPano:LastPhotoDate>
  </rdf:Description>
 </rdf:RDF>
</x:xmpmeta>
<?xpacket end="w"?>"""
    }

    /** Inserts EXIF + XMP APP1 segments right after SOI (and after a JFIF APP0 if present). */
    fun inject(jpeg: ByteArray, exif: ByteArray?, xmp: String): ByteArray {
        require(jpeg.size > 4 && (jpeg[0].toInt() and 0xFF) == 0xFF && (jpeg[1].toInt() and 0xFF) == 0xD8) { "Not a JPEG" }
        var pos = 2
        if ((jpeg[2].toInt() and 0xFF) == 0xFF && (jpeg[3].toInt() and 0xFF) == 0xE0) {
            val len = ((jpeg[4].toInt() and 0xFF) shl 8) or (jpeg[5].toInt() and 0xFF)
            pos = 2 + 2 + len
        }
        val out = ByteArrayOutputStream(jpeg.size + 4096)
        out.write(jpeg, 0, pos)
        if (exif != null) out.write(exif)
        out.write(xmpSegment(xmp))
        out.write(jpeg, pos, jpeg.size - pos)
        return out.toByteArray()
    }

    private fun xmpSegment(xmp: String): ByteArray {
        val header = "http://ns.adobe.com/xap/1.0/".toByteArray(Charsets.US_ASCII) + byteArrayOf(0)
        val data = xmp.toByteArray(Charsets.UTF_8)
        val len = 2 + header.size + data.size
        require(len <= 0xFFFF) { "XMP too large" }
        return byteArrayOf(0xFF.toByte(), 0xE1.toByte(), (len shr 8).toByte(), (len and 0xFF).toByte()) + header + data
    }

    // ------------------------------------------------------------------ minimal EXIF (big-endian TIFF)

    private class Entry(val tag: Int, val type: Int, val count: Int, val value: ByteArray)

    private fun ascii(tag: Int, s: String): Entry {
        val b = s.toByteArray(Charsets.US_ASCII) + byteArrayOf(0)
        return Entry(tag, 2, b.size, b)
    }

    private fun short(tag: Int, v: Int) = Entry(tag, 3, 1, byteArrayOf((v shr 8).toByte(), v.toByte()))
    private fun long(tag: Int, v: Int) = Entry(tag, 4, 1, be32(v))
    private fun be32(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
    private fun be16(v: Int) = byteArrayOf((v shr 8).toByte(), v.toByte())

    /** Serialises one IFD at [ifdOffset] (relative to TIFF start); returns IFD bytes followed by its data area. */
    private fun ifd(entries: List<Entry>, ifdOffset: Int): ByteArray {
        val sorted = entries.sortedBy { it.tag }
        val ifdSize = 2 + 12 * sorted.size + 4
        var dataOffset = ifdOffset + ifdSize
        val head = ByteArrayOutputStream()
        val data = ByteArrayOutputStream()
        head.write(be16(sorted.size))
        for (e in sorted) {
            head.write(be16(e.tag)); head.write(be16(e.type)); head.write(be32(e.count))
            if (e.value.size <= 4) {
                head.write(e.value + ByteArray(4 - e.value.size))
            } else {
                head.write(be32(dataOffset))
                data.write(e.value)
                dataOffset += e.value.size
                if (e.value.size % 2 == 1) { data.write(0); dataOffset++ }
            }
        }
        head.write(be32(0)) // no next IFD
        return head.toByteArray() + data.toByteArray()
    }

    fun exifSegment(width: Int, height: Int, captureMillis: Long, make: String, model: String): ByteArray {
        val dt = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date(captureMillis))
        val ifd0Base = listOf(
            ascii(0x010F, make.ifBlank { "Unknown" }),
            ascii(0x0110, model.ifBlank { "Unknown" }),
            short(0x0112, 1),
            ascii(0x0131, "Sphere360"),
            ascii(0x0132, dt),
        )
        // compute where the Exif sub-IFD will start: header(8) + IFD0 incl. data area
        val ifd0Probe = ifd(ifd0Base + long(0x8769, 0), 8)
        val exifOffset = 8 + ifd0Probe.size
        val ifd0 = ifd(ifd0Base + long(0x8769, exifOffset), 8)
        val exifIfd = ifd(
            listOf(
                ascii(0x9003, dt),
                ascii(0x9004, dt),
                long(0xA002, width),
                long(0xA003, height),
            ), exifOffset
        )
        val tiff = byteArrayOf('M'.code.toByte(), 'M'.code.toByte(), 0, 0x2A, 0, 0, 0, 8) + ifd0 + exifIfd
        val payload = "Exif".toByteArray(Charsets.US_ASCII) + byteArrayOf(0, 0) + tiff
        val len = 2 + payload.size
        return byteArrayOf(0xFF.toByte(), 0xE1.toByte(), (len shr 8).toByte(), (len and 0xFF).toByte()) + payload
    }
}
