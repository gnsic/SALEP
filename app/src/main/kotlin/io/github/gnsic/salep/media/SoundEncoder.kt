// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * Encodes 48 kHz stereo as AAC, so that every sample plays exactly when it should.
 *
 * AAC comes in blocks of 1024 samples, and every encoder puts a silent start in front of the sound.
 * How long it is depends on the encoder, so [measureDelay] finds out. Files could say how much to
 * skip, but Android cannot write that, and Android 10 would ignore it. So a little more silence
 * makes the start a whole number of blocks, and those blocks are left out.
 *
 * The very first block then fades in over 21 ms, because a decoder needs the one before it. That is
 * what happens in every player after a jump, too.
 */
class SoundEncoder(private val writer: Mp4Writer) : Closeable {
    private val name = MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(FORMAT)
        ?: throw ExportException(ExportException.ENCODING, "No AAC encoder")
    private val delay = measureDelay(name)
    private val codec = startEncoder(name, FORMAT) {}.first
    private val info = MediaCodec.BufferInfo()
    private val silence = ShortArray(2 * BLOCK)

    /** Samples that went in, and blocks that came out. */
    private var sent = 0L
    private var blocks = 0L
    private val skipped: Int
    private var wanted = Long.MAX_VALUE
    private var hasEnded = false

    init {
        val extra = Math.floorMod(-delay, BLOCK)
        skipped = (delay + extra) / BLOCK
        try {
            send(silence, extra)
        } catch (error: Exception) {
            codec.release()
            throw error
        }
    }

    /** Encodes the next [count] samples. */
    fun write(samples: ShortArray, count: Int) = send(samples, count)

    /** Waits until all of the [total] samples that were written are in the file. */
    fun finish(total: Long) {
        wanted = (total + BLOCK - 1) / BLOCK
        // They come out only after something else went in.
        repeat(skipped + 2) { send(silence, BLOCK) }
        encoding {
            pump { buffer -> codec.queueInputBuffer(buffer, 0, 0, timeOf(sent), MediaCodec.BUFFER_FLAG_END_OF_STREAM) }
        }
        val deadline = System.nanoTime() + TIMEOUT_NS
        while (!hasEnded) {
            encoding { take(WAIT_US) }
            if (System.nanoTime() > deadline) fail("The sound never ended")
        }
        if (blocks - skipped < wanted) fail("${blocks - skipped} of $wanted blocks of sound came out")
    }

    override fun close() = codec.release()

    private fun send(samples: ShortArray, count: Int) = encoding {
        var at = 0
        while (at < count) {
            pump { buffer ->
                val data = codec.getInputBuffer(buffer) ?: fail("The encoder took its buffer back")
                val part = minOf(count - at, data.capacity() / BYTES_PER_SAMPLE)
                data.clear()
                data.order(ByteOrder.nativeOrder()).asShortBuffer().put(samples, at * 2, part * 2)
                codec.queueInputBuffer(buffer, 0, part * BYTES_PER_SAMPLE, timeOf(sent), 0)
                at += part
                sent += part
            }
        }
    }

    /** Waits for a free buffer and gives it to [fill]. Meanwhile it takes what comes out. */
    private inline fun pump(fill: (Int) -> Unit) {
        val deadline = System.nanoTime() + TIMEOUT_NS
        while (true) {
            while (take(0)) Unit
            val buffer = codec.dequeueInputBuffer(WAIT_US)
            if (buffer >= 0) return fill(buffer)
            if (System.nanoTime() > deadline) fail("The encoder takes no more sound")
        }
    }

    /** Takes what comes out, and writes it unless it is silence from before the start or after the end. */
    private fun take(waitUs: Long): Boolean {
        val buffer = codec.dequeueOutputBuffer(info, waitUs)
        if (buffer == MediaCodec.INFO_TRY_AGAIN_LATER) return false
        if (buffer == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) writer.setFormat(Mp4Writer.Track.SOUND, codec.outputFormat)
        if (buffer < 0) return true
        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
            val block = blocks++ - skipped
            if (block in 0 until wanted) {
                val data = codec.getOutputBuffer(buffer) ?: fail("The encoder took its sound back")
                writer.write(Mp4Writer.Track.SOUND, data, info.offset, info.size, timeOf(block * BLOCK), MediaCodec.BUFFER_FLAG_KEY_FRAME)
            }
        }
        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) hasEnded = true
        codec.releaseOutputBuffer(buffer, false)
        return true
    }

    companion object {
        private const val RATE = 48_000
        private const val BLOCK = 1024
        private const val BYTES_PER_SAMPLE = 4
        private const val WAIT_US = 5_000L
        private const val TIMEOUT_NS = 20_000_000_000L

        private val FORMAT = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, RATE, 2).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, 256_000)
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        }

        /** Where the clicks are, each at another place in its block. */
        private val CLICKS = intArrayOf(5_000, 9_321, 13_777)
        private const val CLICK: Short = 20_000
        private const val LONGEST_DELAY = 4 * BLOCK

        private fun timeOf(sample: Long): Long = sample * 1_000_000 / RATE

        /**
         * How many samples later than it went in the sound comes out, after encoding and decoding.
         * Encodes a few clicks and looks for them. This takes a fraction of a second.
         */
        fun measureDelay(encoder: String): Int = encoding {
            val pcm = ByteBuffer.allocate((CLICKS.last() + 2 * LONGEST_DELAY) * BYTES_PER_SAMPLE).order(ByteOrder.nativeOrder())
            for (click in CLICKS) for (channel in 0..1) pcm.putShort(click * BYTES_PER_SAMPLE + channel * 2, CLICK)
            val size = BLOCK * BYTES_PER_SAMPLE
            val pieces = (0..pcm.capacity() - size step size).map { pcm.array().copyOfRange(it, it + size) }
            val (format, blocks) = startEncoder(encoder, FORMAT) {}.first.runAll(pieces)
            val (decoded, sound) = SoundReader.startDecoder(format).runAll(blocks)
            val samples = stereo(decoded, sound)
            fun loudness(delay: Int) = CLICKS.sumOf { abs(samples.getOrElse((it + delay) * 2) { 0f }.toDouble()) }
            val delay = (0..LONGEST_DELAY).maxBy(::loudness)
            // One that is not clearly there would put all sound in the wrong place.
            if (loudness(delay) < CLICKS.size * CLICK / 32_768.0 / 2) fail("$encoder swallows clicks")
            delay
        }

        private fun stereo(format: MediaFormat, pieces: List<ByteArray>): FloatArray {
            val pcm = Pcm(
                format.getInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT),
                format.getInteger(MediaFormat.KEY_CHANNEL_COUNT),
            )
            val all = ByteBuffer.wrap(ByteArray(pieces.sumOf { it.size })).order(ByteOrder.nativeOrder())
            for (piece in pieces) all.put(piece)
            all.flip()
            val count = pcm.samplesIn(all.remaining())
            return FloatArray(count * 2).also { pcm.toStereo(all, 0, count, it, 0) }
        }

        /** Puts everything through a codec, which ends with it. Also returns the format that comes out. */
        private fun MediaCodec.runAll(input: List<ByteArray>): Pair<MediaFormat, List<ByteArray>> = try {
            val info = MediaCodec.BufferInfo()
            val output = ArrayList<ByteArray>()
            val deadline = System.nanoTime() + TIMEOUT_NS
            var next = 0
            while (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM == 0) {
                if (System.nanoTime() > deadline) fail("$name never ends")
                val free = if (next > input.size) -1 else dequeueInputBuffer(0)
                if (free >= 0) {
                    val piece = input.getOrNull(next)
                    piece?.let { getInputBuffer(free)?.put(it) }
                    val flags = if (piece == null) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
                    queueInputBuffer(free, 0, piece?.size ?: 0, timeOf(next.toLong() * BLOCK), flags)
                    next++
                }
                val buffer = dequeueOutputBuffer(info, WAIT_US)
                if (buffer < 0) continue
                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    output += ByteArray(info.size).also { getOutputBuffer(buffer)?.get(it) }
                }
                releaseOutputBuffer(buffer, false)
            }
            outputFormat to output
        } finally {
            release()
        }
    }
}
