// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import androidx.core.net.toUri
import io.github.gnsic.salep.core.Asset
import io.github.gnsic.salep.core.FrameIndex
import io.github.gnsic.salep.core.SavedProject
import java.io.Closeable

/**
 * Keeps the decoder of one video open until another video is needed, because phones have few.
 *
 * Use it on one thread that has an [Egl] context.
 */
class DecoderHolder(private val context: Context) : Closeable {
    private val events = HandlerThread("decoder events").apply { start() }
    private val eventHandler = Handler(events.looper)
    private var decoder: VideoDecoder? = null
    private var decoding: FrameIndex? = null

    /** The asset that was asked for last. */
    private var current: Asset? = null

    /** Throws [VideoException] if the video is gone or cannot be played. */
    fun decoderFor(project: SavedProject, asset: Asset): VideoDecoder {
        // Every edit makes new assets, so this one still has the same index.
        if (asset === current) decoder?.let { return it }
        val index = project.index(asset.id)
            ?: throw VideoException(VideoException.UNREADABLE, "Asset ${asset.id} has no index")
        if (decoding !== index) release()
        current = asset
        decoder?.let { return it }
        return VideoDecoder(context, asset.uri.toUri(), index, eventHandler).also {
            decoder = it
            decoding = index
        }
    }

    /** Frees the phone's decoder. Also needed after it failed. */
    fun release() {
        decoder?.close()
        decoder = null
        decoding = null
        current = null
    }

    override fun close() {
        release()
        events.quit()
    }
}
