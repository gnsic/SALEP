// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import androidx.core.net.toUri
import io.github.gnsic.salep.core.NativeCore
import io.github.gnsic.salep.core.ProjectState
import io.github.gnsic.salep.core.SavedProject
import java.io.Closeable

/** What a frame of the project looks like. */
enum class Shown {
    PICTURE,
    GAP,

    /** The video file is gone, or its index is. */
    MISSING,

    /** The phone cannot decode this frame. Showing another one instead would be a lie. */
    FAILED,
}

/**
 * Draws any frame of a project, exactly.
 *
 * Rust says which picture goes where, [VideoDecoder] fetches it, and [canvas] draws it. Use it
 * on one thread that has an [Egl] context.
 */
class FrameRenderer(private val context: Context) : Closeable {
    private val values = LongArray(NativeCore.VIDEO_VALUES)
    private val events = HandlerThread("decoder events").apply { start() }
    private val eventHandler = Handler(events.looper)
    private var decoder: VideoDecoder? = null
    private var decoding: Any? = null

    /** Holds the finished picture. */
    val canvas = CanvasRenderer()

    /** Why the last frame was [Shown.MISSING] or [Shown.FAILED]. */
    var problem: VideoException? = null
        private set

    /** [state] must be a state of [project]. */
    fun draw(project: SavedProject, state: ProjectState, frame: Long): Shown {
        problem = null
        val status = project.resolveVideo(state.track, frame, values)
        canvas.begin(state.canvas)
        return when (status) {
            NativeCore.VIDEO_PICTURE -> drawPicture(project, state)
            NativeCore.VIDEO_GAP -> Shown.GAP
            else -> Shown.MISSING
        }
    }

    private fun drawPicture(project: SavedProject, state: ProjectState): Shown {
        try {
            val decoder = decoderFor(project, state, asset = values[0])
            decoder.decode(timeUs = values[2])
            canvas.draw(
                decoder.texture, decoder.matrix,
                x = values[3], y = values[4], width = values[5], height = values[6], rotation = values[7].toInt(),
            )
            return Shown.PICTURE
        } catch (error: VideoException) {
            // The next try starts with a new decoder.
            closeDecoder()
            problem = error
            return if (error.code == VideoException.UNREADABLE) Shown.MISSING else Shown.FAILED
        }
    }

    private fun decoderFor(project: SavedProject, state: ProjectState, asset: Long): VideoDecoder {
        val index = project.index(asset)
            ?: throw VideoException(VideoException.UNREADABLE, "Asset $asset has no index")
        decoder?.let { if (decoding === index) return it }
        closeDecoder()
        val uri = state.assets.first { it.id == asset }.uri.toUri()
        return VideoDecoder(context, uri, index, eventHandler).also {
            decoder = it
            decoding = index
        }
    }

    /** Frees the phone's decoder. The next frame opens one again. */
    fun closeDecoder() {
        decoder?.close()
        decoder = null
        decoding = null
    }

    override fun close() {
        closeDecoder()
        canvas.close()
        events.quit()
    }
}
