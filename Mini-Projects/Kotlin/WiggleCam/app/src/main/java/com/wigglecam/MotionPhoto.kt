package com.wigglecam

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.MediaStore
import java.io.ByteArrayOutputStream

/**
 * Builds a Motion Photo (Google "MotionPhoto" v1 container): a normal JPEG with an XMP block
 * that describes an MP4 appended right after the JPEG's end-of-image marker. The still is the
 * frozen frame; the embedded video is the wiggle loop.
 */
object MotionPhoto {

    fun build(still: Bitmap, mp4: ByteArray, presentationUs: Long): ByteArray {
        val jpeg = ByteArrayOutputStream().also { still.compress(Bitmap.CompressFormat.JPEG, 95, it) }.toByteArray()
        val xmp = xmp(mp4.size, presentationUs).toByteArray(Charsets.UTF_8)
        val ns = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.US_ASCII)
        val segLen = 2 + ns.size + xmp.size
        require(segLen <= 0xFFFF) { "XMP too large" }

        // Insert APP1/XMP after SOI and after an APP0/JFIF segment if one is present.
        var insertAt = 2
        if (jpeg.size > 6 && (jpeg[2].toInt() and 0xFF) == 0xFF && (jpeg[3].toInt() and 0xFF) == 0xE0) {
            insertAt = 4 + (((jpeg[4].toInt() and 0xFF) shl 8) or (jpeg[5].toInt() and 0xFF))
        }
        val out = ByteArrayOutputStream(jpeg.size + segLen + mp4.size + 4)
        out.write(jpeg, 0, insertAt)
        out.write(0xFF); out.write(0xE1)
        out.write((segLen shr 8) and 0xFF); out.write(segLen and 0xFF)
        out.write(ns)
        out.write(xmp)
        out.write(jpeg, insertAt, jpeg.size - insertAt)
        out.write(mp4)
        return out.toByteArray()
    }

    private fun xmp(videoLength: Int, presentationUs: Long) = """<x:xmpmeta xmlns:x="adobe:ns:meta/" x:xmptk="WiggleCam">
  <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
    <rdf:Description rdf:about=""
        xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
        xmlns:Container="http://ns.google.com/photos/1.0/container/"
        xmlns:Item="http://ns.google.com/photos/1.0/container/item/"
      GCamera:MotionPhoto="1"
      GCamera:MotionPhotoVersion="1"
      GCamera:MotionPhotoPresentationTimestampUs="$presentationUs"
      GCamera:MicroVideo="1"
      GCamera:MicroVideoVersion="1"
      GCamera:MicroVideoOffset="$videoLength"
      GCamera:MicroVideoPresentationTimestampUs="$presentationUs">
      <Container:Directory>
        <rdf:Seq>
          <rdf:li rdf:parseType="Resource">
            <Container:Item Item:Mime="image/jpeg" Item:Semantic="Primary" Item:Length="0" Item:Padding="0"/>
          </rdf:li>
          <rdf:li rdf:parseType="Resource">
            <Container:Item Item:Mime="video/mp4" Item:Semantic="MotionPhoto" Item:Length="$videoLength" Item:Padding="0"/>
          </rdf:li>
        </rdf:Seq>
      </Container:Directory>
    </rdf:Description>
  </rdf:RDF>
</x:xmpmeta>"""
}

object MediaSaver {
    fun save(context: Context, bytes: ByteArray, name: String, mime: String): Uri {
        val video = mime.startsWith("video/")
        val collection = if (video) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, if (video) "Movies/WiggleCam" else "Pictures/WiggleCam")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(collection, values) ?: error("MediaStore refused $name")
        try {
            resolver.openOutputStream(uri)?.use { it.write(bytes) } ?: error("Cannot open $uri")
        } catch (t: Throwable) {
            resolver.delete(uri, null, null)
            throw t
        }
        values.clear()
        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        return uri
    }
}
