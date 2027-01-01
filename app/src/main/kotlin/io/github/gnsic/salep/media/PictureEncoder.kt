// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.view.Surface
import io.github.gnsic.salep.core.Timebase
import java.io.Closeable
import java.util.ArrayDeque

/** Encodes every picture that is drawn on [surface], and makes sure that each one comes out. */
class PictureEncoder(encoding: Encoding, timebase: Timebase, private val writer: Mp4Writer) : Closeable {
    private val codec: MediaCodec
    val surface: Surface
    private val info = MediaCodec.BufferInfo()

    /** The times of the pictures that are still inside the encoder. */
    private val inside = ArrayDeque<Long>()

    init {
        val (started, input) = startEncoder(encoding.codec, formatFor(encoding, timebase)) { it.createInputSurface() }
        codec = started
        surface = input
    }

    /** Call this right before a picture for [timeUs] is handed over. */
    fun expect(timeUs: Long) {
        inside.add(timeUs)
    }

    /** Writes what has been encoded so far. */
    fun drain() = encoding {
        while (true) if (!takeOne(0)) break
    }

    /** Waits for all pictures. */
    fun finish() = encoding {
        codec.signalEndOfInputStream()
        while (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM == 0) {
            if (!takeOne(TIMEOUT_US)) fail("${inside.size} pictures never came out")
        }
        if (inside.isNotEmpty()) fail("${inside.size} pictures are missing")
    }

    override fun close() {
        codec.release()
        surface.release()
    }

    private fun takeOne(waitUs: Long): Boolean {
        val buffer = codec.dequeueOutputBuffer(info, waitUs)
        if (buffer == MediaCodec.INFO_TRY_AGAIN_LATER) return false
        if (buffer == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) writer.setFormat(Mp4Writer.Track.PICTURE, codec.outputFormat)
        if (buffer < 0) return true
        // The format has the configuration already.
        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
            val expected = inside.poll()
            if (info.presentationTimeUs != expected) fail("A picture for ${info.presentationTimeUs} came instead of $expected")
            val data = codec.getOutputBuffer(buffer) ?: fail("The encoder took its picture back")
            writer.write(
                Mp4Writer.Track.PICTURE, data, info.offset, info.size, info.presentationTimeUs,
                info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME,
            )
        }
        codec.releaseOutputBuffer(buffer, false)
        return true
    }

    private companion object {
        const val TIMEOUT_US = 20_000_000L
        const val PIXELS_PER_BIT = 5
        const val LEAST_BITS = 2_000_000L

        fun formatFor(encoding: Encoding, timebase: Timebase): MediaFormat {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, encoding.width, encoding.height)
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            val pixels = encoding.width.toLong() * encoding.height * timebase.num / timebase.den
            val bits = maxOf(pixels / PIXELS_PER_BIT, LEAST_BITS)
            val wanted = bits.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            format.setInteger(MediaFormat.KEY_BIT_RATE, encoding.capabilities.videoCapabilities?.bitrateRange?.clamp(wanted) ?: wanted)
            // The encoder only plans its bit rate with this. The times of the pictures are exact.
            format.setInteger(MediaFormat.KEY_FRAME_RATE, (timebase.num + timebase.den / 2) / timebase.den)
            // One second, so that other programs can jump quickly.
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            format.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
            format.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            val better = MediaFormat(format)
            better.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
            return if (encoding.capabilities.isFormatSupported(better)) better else format
        }
    }
}

/** Starts an encoder, after [prepare] has made something of it. */
internal fun <T> startEncoder(name: String, format: MediaFormat, prepare: (MediaCodec) -> T): Pair<MediaCodec, T> {
    val codec = MediaCodec.createByCodecName(name)
    try {
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val prepared = prepare(codec)
        codec.start()
        return codec to prepared
    } catch (error: Exception) {
        codec.release()
        if (error is IllegalStateException || error is IllegalArgumentException) {
            throw ExportException(ExportException.ENCODING, "$name refused $format", error)
        }
        throw error
    }
}

/** MediaCodec reports most failures as an [IllegalStateException]. */
internal inline fun <T> encoding(call: () -> T): T = try {
    call()
} catch (error: IllegalStateException) {
    throw ExportException(ExportException.ENCODING, "The encoder failed", error)
}

internal fun fail(message: String): Nothing = throw ExportException(ExportException.ENCODING, message)
