// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.content.Context
import io.github.gnsic.salep.core.Clip
import io.github.gnsic.salep.core.NativeCore
import io.github.gnsic.salep.core.PictureMove
import io.github.gnsic.salep.core.ProjectState
import io.github.gnsic.salep.core.SavedProject
import io.github.gnsic.salep.core.Track
import java.io.Closeable

/** What a frame of the project looks like. Of several layers, the last one in this list counts. */
enum class Shown {
    GAP,
    PICTURE,

    /** A video or an image is gone, or the index of a video is. */
    MISSING,

    /** The phone cannot decode this frame. Showing another one instead would be a lie. */
    FAILED,
}

/**
 * Draws any frame of a project, exactly.
 *
 * Rust says which picture of each layer goes where. [VideoDecoder] and [Stills] fetch them, and
 * [canvas] draws one over the other. Each is drawn before the next one is fetched, so one decoder is
 * enough for any number of layers. Use it on one thread that has an [Egl] context.
 */
class FrameRenderer(context: Context, mostDecoders: Int = Int.MAX_VALUE) : Closeable {
    private val values = LongArray(NativeCore.VIDEO_VALUES)
    private val decoders = DecoderHolder(context, mostDecoders)
    private val stills = Stills(context)
    private val spot = CanvasRenderer.Spot()

    /** Holds the finished picture. */
    val canvas = CanvasRenderer()

    /** When the last frame starts, counted from the start of the project. */
    val timeUs: Long get() = values[NativeCore.VIDEO_VALUES - 1]

    /** Why the last frame was [Shown.MISSING] or [Shown.FAILED]. */
    var problem: VideoException? = null
        private set

    /** Whether the last frame had more videos than this phone can decode together. */
    var isSlow = false
        private set

    /**
     * Draws [frame]. [state] must be a state of [project]. With [move], that clip is drawn where fingers
     * have moved it. This runs for every frame, so nothing in here may make an object.
     */
    fun draw(project: SavedProject, state: ProjectState, frame: Long, move: PictureMove? = null): Shown {
        problem = null
        var shown = Shown.GAP
        var videos = 0
        decoders.beginFrame()
        stills.beginFrame()
        canvas.begin(state.canvas)
        // A picture that is being moved may not cover what Rust thinks it does.
        val first = if (move == null) positionOf(project.lowestVisible(frame), state) else 0
        for (at in first until state.tracks.size) {
            val track = state.tracks[at]
            val status = project.resolveVideo(track.id, frame, values)
            if (move != null && track.clipAt(frame)?.id == move.clip) move.putInto(values)
            if (status == NativeCore.VIDEO_PICTURE) videos++
            val layer = drawLayer(project, state, track, status)
            if (layer > shown) shown = layer
        }
        isSlow = videos > decoders.most
        return shown
    }

    /** An edit may have just removed the layer. Then everything is drawn. */
    private fun positionOf(track: Long, state: ProjectState): Int {
        for (at in state.tracks.indices) if (state.tracks[at].id == track) return at
        return 0
    }

    private fun drawLayer(project: SavedProject, state: ProjectState, track: Track, status: Int): Shown {
        try {
            when (status) {
                NativeCore.VIDEO_GAP -> return Shown.GAP
                NativeCore.VIDEO_PICTURE -> if (!drawVideo(project, state, track.id)) return Shown.GAP
                NativeCore.VIDEO_IMAGE -> {
                    val asset = state.asset(values[0]) ?: return Shown.GAP
                    if (isSoft()) {
                        stills.drawSoftImage(canvas, asset, spot)
                    } else {
                        stills.drawImage(canvas, asset, values[3], values[4], values[5], values[6])
                    }
                }
                NativeCore.VIDEO_TEXT -> {
                    val text = clip(track, values[0])?.text ?: return Shown.GAP
                    if (isSoft()) {
                        stills.drawSoftText(canvas, text, size = values[1], largest = values[2], on = state.canvas, spot)
                    } else {
                        stills.drawText(canvas, text, values[1], values[3], values[4], values[5], values[6])
                    }
                }
                else -> return Shown.MISSING
            }
            return Shown.PICTURE
        } catch (error: VideoException) {
            if (status == NativeCore.VIDEO_PICTURE) decoders.close(track.id)
            problem = error
            return if (error.code == VideoException.UNREADABLE) Shown.MISSING else Shown.FAILED
        }
    }

    /**
     * Returns false if an edit has just put a new video here. It comes with the next state, and this one
     * has nothing at this frame.
     */
    private fun drawVideo(project: SavedProject, state: ProjectState, layer: Long): Boolean {
        val asset = state.asset(values[0]) ?: return false
        var decoder = decoders.decoderFor(project, asset, layer)
        try {
            decoder.decode(timeUs = values[2])
        } catch (error: VideoException) {
            if (!decoders.makeRoom(error)) throw error
            decoder = decoders.decoderFor(project, asset, layer)
            decoder.decode(timeUs = values[2])
        }
        val rotation = values[7].toInt()
        if (isSoft()) {
            canvas.drawSoft(decoder.texture, decoder.matrix, rotation, spot)
        } else {
            canvas.draw(
                decoder.texture, decoder.matrix,
                x = values[3], y = values[4], width = values[5], height = values[6], rotation = rotation,
            )
        }
        return true
    }

    /** Whether the picture is turned or moves. Then [spot] is where it goes. */
    private fun isSoft(): Boolean {
        if (values[10] == 0L) return false
        spot.around(values[3], values[4], values[5], values[6], sin = values[8], cos = values[9])
        return true
    }

    private fun clip(track: Track, id: Long): Clip? {
        for (at in track.clips.indices) if (track.clips[at].id == id) return track.clips[at]
        return null
    }

    /** Frees the phone's decoders. The next frame opens them again. */
    fun closeDecoders() = decoders.release()

    override fun close() {
        decoders.close()
        stills.close()
        canvas.close()
    }
}
