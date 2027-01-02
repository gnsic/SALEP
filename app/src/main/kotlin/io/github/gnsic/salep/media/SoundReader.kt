// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import io.github.gnsic.salep.media.VideoFile.Companion.mime
import io.github.gnsic.salep.media.VideoFile.Companion.tracks
import java.io.Closeable
import java.io.IOException
import kotlin.math.abs

/**
 * The sound of one file as 48 kHz stereo. Position 0 is the first stored sample of its first
 * audio track, as Rust counts them.
 *
 * Reading on from where the last piece ended continues decoding, so the pieces fit together
 * exactly. Use it on one thread.
 */
class SoundReader(context: Context, uri: Uri) : Closeable {
    private val extractor: MediaExtractor = VideoFile.extractorFor(context, uri)
    private val codec: MediaCodec
    private val output = MediaCodec.BufferInfo()
    private val startUs: Long

    /** Whether Android only guesses where a moment is in the file, and then names the wrong time. */
    private val isGuessed: Boolean

    private var pcm = Pcm(AudioFormat.ENCODING_PCM_16BIT, 2)
    private var resampler: Resampler? = null

    /** Decoded samples at the rate of the file, [size] of them from position [first] on. */
    private var sound = FloatArray(0)
    private var first = 0L
    private var size = 0

    /** Nothing before this position is needed any more. */
    private var keepFrom = 0L

    /** A piece that has come out of the decoder, and its position. */
    private var held = NONE
    private var heldAt = 0L

    /** Where the next piece starts, or [UNKNOWN] after a seek. */
    private var nextAt = UNKNOWN
    private var inputEnded = false
    private var hasInput = false

    /** Where the sound ends. Until the decoder gets there, it is unknown. */
    private var end = Long.MAX_VALUE

    init {
        try {
            val (track, format) = extractor.tracks().firstOrNull { (_, format) -> format.mime.startsWith("audio/") }
                ?: throw VideoException(VideoException.UNREADABLE, "The sound of $uri is gone")
            extractor.selectTrack(track)
            startUs = extractor.sampleTime
            isGuessed = format.mime == MediaFormat.MIMETYPE_AUDIO_MPEG
            codec = startDecoder(format)
        } catch (error: Exception) {
            extractor.release()
            throw error
        }
        try {
            // Only the decoder knows the real rate. Some AAC files name half of it.
            hold()
            if (resampler == null) fail("The decoder gives no sound")
        } catch (error: Exception) {
            close()
            throw if (error is IllegalStateException) failure(error) else error
        }
    }

    /**
     * Writes [count] samples from [position] on into [out], from its sample [at] on. Before the start
     * and after the end of the track there is silence. Throws [VideoException].
     */
    fun read(position: Long, count: Int, out: ShortArray, at: Int) {
        val resampler = resampler ?: return
        val from = maxOf(resampler.firstInput(position), 0)
        val to = resampler.endInput(position + count - 1)
        try {
            if (to > 0 && from < end) decode(from, to, resampler.rate)
        } catch (error: IllegalStateException) {
            // MediaCodec reports most failures like this.
            throw failure(error)
        }
        resampler.run(sound, first, size, position, count, out, at)
    }

    override fun close() {
        codec.release()
        extractor.release()
    }

    /** Makes sure that [sound] has everything between two positions. */
    private fun decode(from: Long, to: Long, rate: Int) {
        keepFrom = from
        // A short way ahead, decoding what is between is quicker than starting again.
        if (from < first || from > first + size + rate) seek(from, rate)
        while (first + size < to) {
            if (held == NONE) hold()
            if (held == NONE) {
                end = first + size
                return
            }
            // Some files have holes in their sound.
            silence(minOf(heldAt, to) - first - size)
            if (heldAt < to) takeHeld()
        }
    }

    private fun seek(position: Long, rate: Int) {
        // A decoder needs what comes before, or the first samples are not the real ones.
        val timeUs = startUs + position * 1_000_000 / rate - LEAD_IN_US
        if (isGuessed) {
            // Counting the packets from the start gives the real time. Nothing is decoded for this.
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            while (extractor.sampleTime < timeUs) if (!extractor.advance()) break
        } else {
            extractor.seekTo(maxOf(timeUs, startUs), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        }
        if (hasInput) codec.flush()
        held = NONE
        nextAt = UNKNOWN
        inputEnded = false
        hasInput = false
        first = position
        size = 0
    }

    /** Waits for the next piece. At the end there is none. */
    private fun hold() {
        val deadline = System.nanoTime() + TIMEOUT_NS
        while (true) {
            fillInput()
            val buffer = codec.dequeueOutputBuffer(output, WAIT_US)
            if (buffer == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                useFormat(codec.outputFormat)
            } else if (buffer >= 0) {
                val hasEnded = output.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                if (output.size > 0) {
                    held = buffer
                    heldAt = positionOf(output.presentationTimeUs)
                    return
                }
                codec.releaseOutputBuffer(buffer, false)
                if (hasEnded) return
            } else if (System.nanoTime() > deadline) {
                fail("Waited too long for sound")
            }
        }
    }

    /**
     * Counting is exact. The times in a file are rounded, so they only say where decoding started,
     * and where sound is missing.
     */
    private fun positionOf(timeUs: Long): Long {
        val rate = resampler?.rate ?: fail("Sound came before its format")
        val stored = Math.floorDiv((timeUs - startUs) * rate + 500_000, 1_000_000L)
        return if (nextAt == UNKNOWN || abs(stored - nextAt) > rate / LARGEST_JITTER) stored else nextAt
    }

    private fun takeHeld() {
        val buffer = codec.getOutputBuffer(held) ?: fail("The decoder took its sound back")
        val count = pcm.samplesIn(buffer.remaining())
        nextAt = heldAt + count
        // Also leaves out what has only been decoded to get here.
        val skip = (maxOf(first + size - heldAt, 0)).coerceAtMost(count.toLong()).toInt()
        val at = makeRoom(count - skip)
        pcm.toStereo(buffer, skip, count - skip, sound, at)
        size += count - skip
        codec.releaseOutputBuffer(held, false)
        held = NONE
    }

    private fun silence(count: Long) {
        if (count <= 0) return
        val at = makeRoom(count.toInt())
        sound.fill(0f, at * 2, (at + count.toInt()) * 2)
        size += count.toInt()
    }

    /** Returns where [count] more samples fit in [sound]. It stops growing after a moment. */
    private fun makeRoom(count: Int): Int {
        if ((size + count) * 2 > sound.size) {
            val old = (keepFrom - first).coerceIn(0, size.toLong()).toInt()
            size -= old
            first += old
            val bigger = if ((size + count) * 2 > sound.size) FloatArray((size + count) * 4) else sound
            sound.copyInto(bigger, 0, old * 2, (old + size) * 2)
            sound = bigger
        }
        return size
    }

    private fun useFormat(format: MediaFormat) {
        val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        if (resampler != null && resampler?.rate != rate) fail("The rate changes to $rate")
        if (resampler == null) resampler = Resampler(rate)
        pcm = Pcm(
            format.getInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT),
            format.getInteger(MediaFormat.KEY_CHANNEL_COUNT),
        )
    }

    private fun fillInput() {
        while (!inputEnded) {
            val buffer = codec.dequeueInputBuffer(0)
            if (buffer < 0) return
            hasInput = true
            val size = extractor.readSampleData(codec.getInputBuffer(buffer)!!, 0)
            if (size < 0) {
                codec.queueInputBuffer(buffer, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                inputEnded = true
            } else {
                codec.queueInputBuffer(buffer, 0, size, extractor.sampleTime, 0)
                extractor.advance()
            }
        }
    }

    private fun failure(cause: Exception) = VideoException(VideoException.DECODING, "The sound decoder failed", cause)

    private fun fail(message: String): Nothing = throw VideoException(VideoException.DECODING, message)

    internal companion object {
        private const val NONE = -1
        private const val UNKNOWN = Long.MIN_VALUE
        private const val WAIT_US = 5_000L
        private const val TIMEOUT_NS = 5_000_000_000L

        /** Enough for every kind of sound that Android plays. Opus needs the most, 80 ms. */
        private const val LEAD_IN_US = 200_000L

        /** Times may be wrong by up to 1/20 second. Cameras note them when the sound arrives. */
        private const val LARGEST_JITTER = 20

        /** Android 10 knows these too, but has no names for them. */
        private const val ENCODER_DELAY = "encoder-delay"
        private const val ENCODER_PADDING = "encoder-padding"

        fun startDecoder(format: MediaFormat): MediaCodec {
            val name = MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(format)
                ?: throw VideoException(VideoException.UNSUPPORTED, "No decoder for $format")
            val wanted = MediaFormat(format)
            // Otherwise the decoder leaves out the start, and every position would be too early.
            wanted.setInteger(ENCODER_DELAY, 0)
            wanted.setInteger(ENCODER_PADDING, 0)
            val codec = try {
                MediaCodec.createByCodecName(name)
            } catch (error: IOException) {
                throw VideoException(VideoException.UNSUPPORTED, "$name does not start", error)
            }
            try {
                codec.configure(wanted, null, null, 0)
                codec.start()
                return codec
            } catch (error: Exception) {
                codec.release()
                if (error is IllegalStateException || error is IllegalArgumentException) {
                    throw VideoException(VideoException.UNSUPPORTED, "$name refused $wanted", error)
                }
                throw error
            }
        }
    }
}
