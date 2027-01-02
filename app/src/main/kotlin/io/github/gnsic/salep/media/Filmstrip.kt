// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.content.Context
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.createBitmap
import io.github.gnsic.salep.core.Asset
import io.github.gnsic.salep.core.Canvas
import io.github.gnsic.salep.core.SavedProject
import io.github.gnsic.salep.core.Thumbnail
import java.io.Closeable
import java.nio.ByteBuffer

/**
 * Makes the thumbnails of the timeline, and keeps the latest ones in memory.
 *
 * Only what was last asked for with [want] is made. Everything else that is still waiting, or even
 * being decoded, is dropped. Each thumbnail shows exactly the source frame that Rust chose.
 * [onReady] is called on a background thread after each new one.
 */
class Filmstrip(private val context: Context, private val onReady: () -> Unit) : Closeable {
    /** Asset IDs are never used twice in a project, so an old picture cannot belong to a new video. */
    private data class Key(val asset: Long, val sourceFrame: Long, val height: Int)

    private class Request(val key: Key, val asset: Asset, val timeUs: Long)

    private class Wanted(val project: SavedProject, val requests: List<Request>) {
        val keys = requests.mapTo(HashSet()) { it.key }

        /** What this phone could not make. It is tried again with the next [want]. */
        val failed = HashSet<Key>()
    }

    private class Tools(context: Context) : Closeable {
        val egl = Egl()
        val canvas = CanvasRenderer()
        val decoders = DecoderHolder(context)

        override fun close() {
            decoders.close()
            canvas.close()
            egl.close()
        }
    }

    private val pictures = object : LruCache<Key, ImageBitmap>(CACHE_BYTES) {
        override fun sizeOf(key: Key, value: ImageBitmap) = value.width * value.height * BYTES_PER_PIXEL
    }
    private val thread = HandlerThread("filmstrip").apply { start() }
    private val handler = Handler(thread.looper)

    /** Exists only on [thread], from the first thumbnail on. */
    private val tools = lazy { Tools(context) }
    private val nextPicture = Runnable(::makeNext)
    private val freeDecoder = Runnable { if (tools.isInitialized()) tools.value.decoders.release() }

    @Volatile
    private var wanted: Wanted? = null

    @Volatile
    private var isPaused = false

    /** The picture of source frame [sourceFrame], or null if it is not there yet. */
    fun picture(asset: Long, sourceFrame: Long, height: Int): ImageBitmap? = pictures[Key(asset, sourceFrame, height)]

    /** Asks for [thumbnails], the most urgent first, instead of all that was asked for before. */
    fun want(project: SavedProject, assets: List<Asset>, thumbnails: List<Thumbnail>, height: Int) {
        val byId = assets.associateBy { it.id }
        val requests = thumbnails.mapNotNull { thumbnail ->
            val asset = byId[thumbnail.asset] ?: return@mapNotNull null
            Request(Key(asset.id, thumbnail.sourceFrame, height), asset, thumbnail.timeUs)
        }
        wanted = Wanted(project, requests)
        handler.removeCallbacks(nextPicture)
        handler.post(nextPicture)
    }

    /** Makes nothing and frees the decoder until [resume]. An export may need it. */
    fun pause() {
        isPaused = true
        handler.post(freeDecoder)
    }

    fun resume() {
        isPaused = false
        handler.post(nextPicture)
    }

    override fun close() {
        wanted = null
        handler.post {
            if (tools.isInitialized()) tools.value.close()
            thread.quit()
        }
    }

    private fun makeNext() {
        val list = wanted?.takeIf { !isPaused } ?: return
        handler.removeCallbacks(freeDecoder)
        val request = list.requests.firstOrNull { it.key !in list.failed && pictures[it.key] == null }
        if (request == null) {
            // The phone has few decoders, so this one is only kept while thumbnails are needed.
            handler.postDelayed(freeDecoder, IDLE_MS)
            return
        }
        try {
            val picture = make(list.project, request)
            if (picture != null) {
                pictures.put(request.key, picture)
                onReady()
            }
        } catch (error: VideoException) {
            tools.value.decoders.release()
            // If one frame cannot be decoded, the others may still work.
            val isOnlyThis = error.code == VideoException.DECODING
            list.requests.filter { it.key.asset == request.key.asset && (!isOnlyThis || it.key == request.key) }
                .mapTo(list.failed) { it.key }
        }
        handler.removeCallbacks(nextPicture)
        handler.post(nextPicture)
    }

    /** Returns null if the picture was no longer wanted before it was ready. */
    private fun make(project: SavedProject, request: Request): ImageBitmap? {
        val (canvas, decoders) = tools.value.run { canvas to decoders }
        val decoder = decoders.decoderFor(project, request.asset)
        if (!decoder.decode(request.timeUs) { wanted?.keys?.contains(request.key) == true }) return null

        val height = request.key.height
        val width = widthFor(request.asset, height)
        val whole = wholeWidth(request.asset, height).toLong()
        canvas.begin(Canvas(width, height))
        // Upside down, because OpenGL gives the lowest row first and a bitmap starts with the highest.
        canvas.draw(
            decoder.texture, decoder.matrix,
            x = (width - whole) * UNITS / 2, y = height * UNITS, width = whole * UNITS, height = -height * UNITS,
            rotation = request.asset.rotation,
        )
        val pixels = ByteBuffer.allocateDirect(width * height * BYTES_PER_PIXEL)
        GLES30.glReadPixels(0, 0, width, height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixels)
        val bitmap = createBitmap(width, height)
        bitmap.copyPixelsFromBuffer(pixels)
        bitmap.prepareToDraw()
        return bitmap.asImageBitmap()
    }

    companion object {
        private const val CACHE_BYTES = 32 * 1024 * 1024
        private const val BYTES_PER_PIXEL = 4
        private const val IDLE_MS = 2_000L

        /** [CanvasRenderer] measures in 1/256 pixels. */
        private const val UNITS = 256L

        /** Extremely wide pictures are cut off at the sides. */
        private const val WIDEST = 4

        private fun wholeWidth(asset: Asset, height: Int): Int = maxOf(height.toLong() * asset.width / asset.height, 1).toInt()

        /** How wide the thumbnails of [asset] are. */
        fun widthFor(asset: Asset, height: Int): Int = minOf(wholeWidth(asset, height), height * WIDEST)
    }
}
