// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.content.Context
import androidx.core.net.toUri
import io.github.gnsic.salep.core.ProjectState
import io.github.gnsic.salep.core.SavedProject
import io.github.gnsic.salep.core.TrackKind
import java.io.IOException
import java.util.concurrent.CancellationException

/**
 * Makes a video file of a project, as H.264 and AAC in MP4.
 *
 * It draws and mixes with the same renderers as the preview. Every frame is waited for, and if one
 * cannot be shown, the export stops instead of leaving it out.
 */
class Exporter(private val context: Context, private val project: SavedProject, private val state: ProjectState) {
    /**
     * Blocks the thread until the file is finished. It must not have an [Egl] context yet.
     *
     * [onFrame] gets the number of finished frames. It can throw to stop early. If the export does
     * not finish, nothing of it stays behind. Returns false if
     * this phone cannot play the sound of a video, which is then silent like in the preview. Throws
     * [IOException], which is an [ExportException] if more is known.
     */
    fun run(file: ExportFile, onFrame: (Long) -> Unit): Boolean {
        var isFinished = false
        try {
            return makeFile(file, onFrame).also { isFinished = true }
        } finally {
            if (!isFinished) file.discard()
        }
    }

    private fun makeFile(file: ExportFile, onFrame: (Long) -> Unit): Boolean = try {
        checkFiles()
        file.refuseIfIn(state.assets)
        val encoding = VideoEncoders.encodingFor(state.canvas) ?: fail("No encoder for ${state.canvas}")
        file.clear()
        val hasAllSound = Mp4Writer(file.descriptor, rotation = if (encoding.isTurned) 90 else 0, state.timebase).use { writer ->
            PictureEncoder(encoding, state.timebase, writer).use { pictures ->
                SoundEncoder(writer).use { sound -> render(encoding, pictures, sound, onFrame) }
            }.also { writer.finish() }
        }
        file.finish()
        hasAllSound
    } catch (error: CancellationException) {
        throw error
    } catch (error: VideoException) {
        throw ExportException(ExportException.ENCODING, "The export failed", error)
    } catch (error: IllegalStateException) {
        throw ExportException(ExportException.ENCODING, "The export failed", error)
    }

    /** Otherwise the end of a long export could be the first to notice that a file is gone. */
    private fun checkFiles() {
        val clips = state.tracks.flatMap { it.clips }.filter { it.text == null }
        for (clip in clips.sortedBy { it.start }.distinctBy { it.asset }) {
            try {
                val asset = state.asset(clip.asset) ?: throw IOException("No asset")
                when (asset.kind) {
                    TrackKind.VIDEO -> {
                        if (!asset.hasIndex) throw IOException("No index")
                        VideoFile.open(context, asset.uri.toUri()).close()
                    }
                    TrackKind.IMAGE -> ImageFile.read(context, asset.uri.toUri())
                    else -> VideoFile.extractorFor(context, asset.uri.toUri()).release()
                }
            } catch (error: IOException) {
                throw ExportException(ExportException.MISSING, "Asset ${clip.asset} cannot be opened", error, clip.start)
            }
        }
    }

    private fun render(encoding: Encoding, pictures: PictureEncoder, sound: SoundEncoder, onFrame: (Long) -> Unit): Boolean =
        Egl(forEncoder = true).use { egl ->
            val window = egl.window(pictures.surface) ?: fail("The encoder has no surface")
            try {
                FrameRenderer(context).use { frames ->
                    // A used one would have other noise in its sound.
                    SoundRenderer(context).use { mixer ->
                        for (frame in 0 until state.length) {
                            egl.use(window)
                            val shown = frames.draw(project, state, frame)
                            if (shown != Shown.PICTURE && shown != Shown.GAP) {
                                throw ExportException(ExportException.MISSING, "Frame $frame is $shown", frames.problem, frame)
                            }
                            if (encoding.isTurned) {
                                frames.canvas.copyToWindowTurned()
                            } else {
                                frames.canvas.copyToWindow(encoding.width, encoding.height)
                            }
                            pictures.expect(frames.timeUs)
                            egl.setTime(window, frames.timeUs)
                            // This waits while the encoder is busy.
                            if (!egl.show(window)) fail("The encoder refused frame $frame")
                            pictures.drain()
                            val count = mixer.render(project, state, frame)
                            sound.write(mixer.samples, count)
                            onFrame(frame + 1)
                        }
                        pictures.finish()
                        sound.finish(project.sampleAt(state.length))
                        !mixer.isMissingSound
                    }
                }
            } finally {
                egl.use(null)
                egl.destroy(window)
            }
        }
}
