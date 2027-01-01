// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import io.github.gnsic.salep.core.ProjectState
import io.github.gnsic.salep.core.SalepCoreException
import io.github.gnsic.salep.core.SavedProject
import java.io.Closeable

/** Says which frame is heard now. Everything on the screen follows it. */
interface PlaybackClock {
    /** The frame that is heard now. It never goes back, and stays on the last frame at the end. */
    fun frame(): Long

    /** How long it takes until [frame] is heard. */
    fun millisUntil(frame: Long): Long
}

/**
 * Plays the sound of a project, with all the work on its own thread.
 *
 * The sound card is the clock: it reports which sample is heard, and Rust says which frame that is.
 * Sound never waits for the picture.
 */
class Playback(context: Context) : Closeable {
    private val thread = HandlerThread("sound", Process.THREAD_PRIORITY_AUDIO).apply { start() }
    private val handler = Handler(thread.looper)

    /** Used only on [thread]. */
    private val sound = SoundRenderer(context)
    private var run: Run? = null

    /** Starts at frame [from], and stops what was playing before. */
    fun play(project: SavedProject, state: ProjectState, from: Long): Run {
        stop()
        return Run(project, state, from).also {
            run = it
            handler.post(it)
        }
    }

    /** Is silent at once. */
    fun stop() {
        run?.stop()
        run = null
    }

    override fun close() {
        stop()
        handler.post {
            sound.close()
            thread.quit()
        }
    }

    /** From pressing play until something stops it. */
    inner class Run internal constructor(
        private val project: SavedProject,
        state: ProjectState,
        private val from: Long,
    ) : Runnable, PlaybackClock {
        /**
         * After an edit, set this to the new state. What is played up to half a second later is still
         * the old one. A split changes no sample, so nobody hears it.
         */
        @Volatile
        var state: ProjectState = state

        /** True once the last frame has been heard, or nothing can be played. */
        @Volatile
        var hasEnded = false
            private set

        /** Whether the sound of a video cannot be played. Its clips are silent. */
        @Volatile
        var isMissingSound = false
            private set

        /** Whether Android gives the app no way to play sound. */
        @Volatile
        var isRefused = false
            private set

        @Volatile
        private var isStopped = false

        /** Guards what follows, so that nobody asks a sound card that is already closed. */
        private val lock = Any()

        /** What the sound card said last, and when it was asked. Before that there is nothing. */
        private val timestamp = AudioTimestamp()
        private var hasTimestamp = false
        private var askedAt = NOT_STARTED
        private var track: AudioTrack? = null
        private var startedAt = NOT_STARTED

        /** How many samples were handed over, and how many of them have been heard. */
        private var written = 0L
        private var heard = 0L

        private val firstSample = project.sampleAt(from)

        override fun run() {
            try {
                sound.retry()
                playAll()
            } catch (_: SalepCoreException) {
                // The project was closed in the meantime.
            } catch (_: UnsupportedOperationException) {
                isRefused = true
            } catch (_: IllegalStateException) {
                isRefused = true
            } finally {
                synchronized(lock) {
                    track?.release()
                    track = null
                }
                hasEnded = true
            }
        }

        internal fun stop() {
            isStopped = true
            synchronized(lock) { if (startedAt != NOT_STARTED) track?.pause() }
        }

        private fun playAll() {
            val track = synchronized(lock) { if (isStopped) null else openTrack().also { track = it } } ?: return
            var frame = from
            // After the last frame this writes silence, because Android only starts with a full buffer.
            while (!isStopped && heardSample() < project.sampleAt(state.length)) {
                val size = sound.render(project, state, frame) * CHANNELS
                isMissingSound = sound.isMissingSound
                if (!write(track, size)) return
                frame++
            }
        }

        /** Returns false if it was stopped, or has come to the end, before everything was written. */
        private fun write(track: AudioTrack, size: Int): Boolean {
            var at = 0
            while (true) {
                val taken = track.write(sound.samples, at, size - at, AudioTrack.WRITE_NON_BLOCKING)
                if (taken < 0) throw IllegalStateException("AudioTrack refused the sound: $taken")
                at += taken
                synchronized(lock) {
                    written += taken / CHANNELS
                    // Starting with a full buffer leaves the most time for everything else.
                    if (at < size && startedAt == NOT_STARTED && !isStopped) {
                        track.play()
                        startedAt = System.nanoTime()
                    }
                }
                if (at == size) return true
                if (isStopped || heardSample() >= project.sampleAt(state.length)) return false
                Thread.sleep(WAIT_MS)
            }
        }

        /** The sample of the timeline that is heard now. */
        private fun heardSample(): Long = synchronized(lock) {
            val track = track
            if (track != null && startedAt != NOT_STARTED) {
                val now = System.nanoTime()
                // In between, time is simply counted on. Asking makes an object, so not every time.
                if (!hasTimestamp || now - askedAt > NANOS / 10) {
                    hasTimestamp = track.getTimestamp(timestamp) && timestamp.framePosition > 0
                    askedAt = now
                }
                val played = when {
                    hasTimestamp ->
                        timestamp.framePosition + (now - timestamp.nanoTime) * Resampler.OUTPUT_RATE / NANOS
                    // Some phones never say when a sample is heard, only when it is taken.
                    now - startedAt > NANOS -> track.playbackHeadPosition.toLong() and 0xFFFF_FFFFL
                    // The first samples are on their way.
                    else -> 0
                }
                // When the sound runs dry, time stands still.
                heard = played.coerceIn(heard, maxOf(written, heard))
            }
            firstSample + heard
        }

        override fun frame(): Long = minOf(project.frameAtSample(heardSample()), maxOf(state.length - 1, 0))

        override fun millisUntil(frame: Long): Long =
            maxOf(project.sampleAt(frame) - heardSample(), 0) * 1_000 / Resampler.OUTPUT_RATE
    }

    private companion object {
        const val CHANNELS = 2
        const val NANOS = 1_000_000_000L
        const val NOT_STARTED = Long.MIN_VALUE
        const val WAIT_MS = 15L

        /** Half a second: enough to open the next video while this one is heard. */
        const val BUFFER_BYTES = Resampler.OUTPUT_RATE / 2 * CHANNELS * Short.SIZE_BYTES

        fun openTrack(): AudioTrack {
            val format = AudioFormat.Builder()
                .setSampleRate(Resampler.OUTPUT_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build()
            return AudioTrack.Builder().setAudioAttributes(ATTRIBUTES).setAudioFormat(format)
                .setBufferSizeInBytes(BUFFER_BYTES).build()
        }
    }
}

/** What kind of sound a video editor makes, for Android's volume and for other apps. */
internal val ATTRIBUTES: AudioAttributes = AudioAttributes.Builder()
    .setUsage(AudioAttributes.USAGE_MEDIA)
    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
    .build()
