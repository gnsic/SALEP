// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.Size
import java.io.IOException
import org.json.JSONObject

/** Everything an import needs to know about an image. [width] and [height] are those of the upright one. */
class ImageInfo(private val uri: Uri, private val name: String, private val width: Int, private val height: Int) {
    /** In the form `NativeCore.assetAdd` expects. */
    fun toJson(): JSONObject = JSONObject()
        .put("kind", "image")
        .put("uri", uri.toString())
        .put("name", name)
        .put("width", width)
        .put("height", height)
}

/** Reads images with Android's own decoder. Both functions throw [VideoException]. */
object ImageFile {
    /** A larger picture would need too much memory. It is made smaller while it is read. */
    const val LARGEST_SIDE = 4_096

    /** Also reads all pixels once, so an image that is damaged is never added. */
    fun read(context: Context, uri: Uri): ImageInfo {
        var size = Size(0, 0)
        decode(context, uri, LARGEST_SIDE) { size = it }.recycle()
        return ImageInfo(uri, displayName(context, uri), size.width, size.height)
    }

    /**
     * The upright picture in sRGB, with its sides at most [largestSide] long. As always on Android, its
     * colours are multiplied by their transparency. [onSize] gets the size in the file.
     */
    fun decode(context: Context, uri: Uri, largestSide: Int, onSize: (Size) -> Unit = {}): Bitmap {
        try {
            val source = ImageDecoder.createSource(context.contentResolver, uri)
            val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                onSize(info.size)
                // OpenGL needs the pixels in normal memory.
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
                val longest = maxOf(info.size.width, info.size.height)
                if (longest > largestSide) {
                    fun smaller(side: Int) = maxOf((side.toLong() * largestSide / longest).toInt(), 1)
                    decoder.setTargetSize(smaller(info.size.width), smaller(info.size.height))
                }
            }
            if (bitmap.config == Bitmap.Config.ARGB_8888) return bitmap
            // Some images have more than 8 bits per colour.
            return bitmap.copy(Bitmap.Config.ARGB_8888, false).also { bitmap.recycle() }
        } catch (error: IOException) {
            throw VideoException(VideoException.UNREADABLE, "Cannot read $uri", error)
        } catch (error: SecurityException) {
            throw VideoException(VideoException.UNREADABLE, "No access to $uri", error)
        } catch (error: OutOfMemoryError) {
            throw VideoException(VideoException.UNSUPPORTED_FILE, "No memory for $uri", error)
        }
    }
}
