// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.content.Context
import androidx.core.net.toUri
import io.github.gnsic.salep.core.Asset
import io.github.gnsic.salep.core.NativeCore
import io.github.gnsic.salep.core.ProjectState
import io.github.gnsic.salep.core.SavedProject
import java.io.Closeable

/**
 * Makes the sound of any frame of a project, as 48 kHz stereo.
 *
 * Rust says which samples of which video are heard, and [SoundReader] fetches them. Everything else
 * is silent. Use it on one thread.
 */
class SoundRenderer(private val context: Context) : Closeable {
    /** An open video. Without a [reader] it cannot be heard. */
    private class Source(val asset: Long, val reader: SoundReader?)

    private val sources = ArrayList<Source>(MOST_SOURCES)
    private var segments = LongArray(4 * NativeCore.AUDIO_VALUES)

    /** The sound of the last frame, with a left and a right value for each sample. */
    var samples = ShortArray(4096)
        private set

    /** Whether a video has sound that this phone cannot play. [retry] forgets it. */
    var isMissingSound = false
        private set

    /** Fills [samples] with [frame] and returns how many there are. [state] must be of [project]. */
    fun render(project: SavedProject, state: ProjectState, frame: Long): Int {
        val start = project.sampleAt(frame)
        val count = (project.sampleAt(frame + 1) - start).toInt()
        if (samples.size < count * 2) samples = ShortArray(count * 2)
        samples.fill(0, 0, count * 2)
        var found = project.resolveAudio(state.track, frame, frame + 1, segments)
        while (found * NativeCore.AUDIO_VALUES > segments.size) {
            segments = LongArray(found * NativeCore.AUDIO_VALUES)
            found = project.resolveAudio(state.track, frame, frame + 1, segments)
        }
        for (segment in 0 until found) {
            val at = segment * NativeCore.AUDIO_VALUES
            // An edit may have just put a new video here. It comes with the next state.
            val asset = state.asset(segments[at]) ?: continue
            read(asset, segments[at + 2], segments[at + 3].toInt(), (segments[at + 1] - start).toInt())
        }
        return count
    }

    private fun read(asset: Asset, position: Long, count: Int, at: Int) {
        val reader = sourceOf(asset).reader ?: return
        try {
            reader.read(position, count, samples, at)
        } catch (error: VideoException) {
            samples.fill(0, at * 2, (at + count) * 2)
            reader.close()
            sources[sources.size - 1] = silent(asset, error)
        }
    }

    /** The source that was used last is at the end. */
    private fun sourceOf(asset: Asset): Source {
        for (at in sources.indices.reversed()) {
            val source = sources[at]
            if (source.asset != asset.id) continue
            if (at != sources.size - 1) {
                sources.removeAt(at)
                sources.add(source)
            }
            return source
        }
        if (sources.size == MOST_SOURCES) sources.removeAt(0).reader?.close()
        val source = try {
            Source(asset.id, SoundReader(context, asset.uri.toUri()))
        } catch (error: VideoException) {
            silent(asset, error)
        }
        sources.add(source)
        return source
    }

    private fun silent(asset: Asset, error: VideoException): Source {
        // If the whole video is gone, the preview says so.
        if (error.code != VideoException.UNREADABLE) isMissingSound = true
        return Source(asset.id, null)
    }

    /** Tries videos again that could not be heard. */
    fun retry() {
        isMissingSound = false
        sources.removeAll { it.reader == null }
    }

    override fun close() {
        for (source in sources) source.reader?.close()
        sources.clear()
    }

    private companion object {
        /** So that cuts back and forth between a few videos do not open them every time. */
        const val MOST_SOURCES = 4
    }
}
