// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.content.Context
import androidx.core.net.toUri
import io.github.gnsic.salep.core.Asset
import io.github.gnsic.salep.core.NativeCore
import io.github.gnsic.salep.core.ProjectState
import io.github.gnsic.salep.core.SavedProject
import io.github.gnsic.salep.core.Track
import io.github.gnsic.salep.core.TrackKind
import java.io.Closeable

/**
 * Makes the sound of any frame of a project, as 48 kHz stereo.
 *
 * Rust says which samples of which file are heard on each layer, [SoundReader] fetches them, and
 * [Mixer] adds the layers. Everything else is silent. Use it on one thread.
 */
class SoundRenderer(private val context: Context) : Closeable {
    /** An open file for one layer. Without a [reader] it cannot be heard. */
    private class Source(val track: Long, val asset: Long, val reader: SoundReader?)

    private val sources = ArrayList<Source>()
    private val mixer = Mixer()

    /** What one layer adds. */
    private var piece = ShortArray(4096)
    private var mostSources = SPARE_SOURCES
    private var segments = LongArray(4 * NativeCore.AUDIO_VALUES)

    /** The sound of the last frame, with a left and a right value for each sample. */
    var samples = ShortArray(4096)
        private set

    /** Whether a file has sound that this phone cannot play. [retry] forgets it. */
    var isMissingSound = false
        private set

    /** Fills [samples] with [frame] and returns how many there are. [state] must be of [project]. */
    fun render(project: SavedProject, state: ProjectState, frame: Long): Int {
        val start = project.sampleAt(frame)
        val count = (project.sampleAt(frame + 1) - start).toInt()
        if (samples.size < count * 2) samples = ShortArray(count * 2)
        mixer.begin(count)
        mostSources = SPARE_SOURCES
        for (at in state.tracks.indices) if (state.tracks[at].kind.hasSound) mostSources++
        for (at in state.tracks.indices) {
            val track = state.tracks[at]
            if (track.kind.hasSound && track.volume > 0) add(project, state, track, frame, start)
        }
        mixer.finish(samples, count)
        return count
    }

    private fun add(project: SavedProject, state: ProjectState, track: Track, frame: Long, start: Long) {
        var found = project.resolveAudio(track.id, frame, frame + 1, segments)
        while (found * NativeCore.AUDIO_VALUES > segments.size) {
            segments = LongArray(found * NativeCore.AUDIO_VALUES)
            found = project.resolveAudio(track.id, frame, frame + 1, segments)
        }
        for (segment in 0 until found) {
            val at = segment * NativeCore.AUDIO_VALUES
            // An edit may have just put a new file here. It comes with the next state.
            val asset = state.asset(segments[at]) ?: continue
            val count = segments[at + 3].toInt()
            if (read(track.id, asset, segments[at + 2], count)) {
                mixer.add(piece, (segments[at + 1] - start).toInt(), count, track.volume)
            }
        }
    }

    /** Fills [piece], or returns false if nothing can be heard. */
    private fun read(track: Long, asset: Asset, position: Long, count: Int): Boolean {
        val reader = sourceOf(track, asset).reader ?: return false
        if (piece.size < count * 2) piece = ShortArray(count * 2)
        try {
            reader.read(position, count, piece, 0)
            return true
        } catch (error: VideoException) {
            reader.close()
            sources[sources.size - 1] = silent(track, asset, error)
            return false
        }
    }

    /**
     * The source that was used last is at the end. There are always more than one frame needs, so this
     * never closes one that is heard now.
     */
    private fun sourceOf(track: Long, asset: Asset): Source {
        for (at in sources.indices.reversed()) {
            val source = sources[at]
            if (source.asset != asset.id || source.track != track) continue
            if (at != sources.size - 1) {
                sources.removeAt(at)
                sources.add(source)
            }
            return source
        }
        while (sources.size >= mostSources) sources.removeAt(0).reader?.close()
        val source = try {
            Source(track, asset.id, SoundReader(context, asset.uri.toUri()))
        } catch (error: VideoException) {
            silent(track, asset, error)
        }
        sources.add(source)
        return source
    }

    private fun silent(track: Long, asset: Asset, error: VideoException): Source {
        // If a whole video is gone, the preview says so.
        if (error.code != VideoException.UNREADABLE || asset.kind == TrackKind.AUDIO) isMissingSound = true
        return Source(track, asset.id, null)
    }

    /** Tries files again that could not be heard. */
    fun retry() {
        isMissingSound = false
        sources.removeAll { it.reader == null }
    }

    override fun close() {
        for (source in sources) source.reader?.close()
        sources.clear()
    }

    private companion object {
        /** So that cuts back and forth between a few files do not open them every time. */
        const val SPARE_SOURCES = 3
    }
}
