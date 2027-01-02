// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.opengl.GLES30
import android.os.Build
import android.os.Handler
import android.view.Surface
import io.github.gnsic.salep.core.FrameIndex
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Decodes exact frames of one video into an external OpenGL texture.
 *
 * Use it on one thread that has an [Egl] context. [events] must be on another thread, because
 * it says when a picture has arrived while the first one waits.
 */
class VideoDecoder(context: Context, uri: Uri, private val index: FrameIndex, events: Handler) : Closeable {
    private val file = VideoFile.open(context, uri)
    private val extractor = file.extractor
    private val names = IntArray(1)
    private val arrivals = Semaphore(0)
    private val surfaceTexture: SurfaceTexture
    private val surface: Surface
    private val codec: MediaCodec
    private val output = MediaCodec.BufferInfo()

    /** The texture that holds the frame, and how to read it. */
    val texture: Int
    val matrix = FloatArray(16)

    /** The time of the frame in [texture]. */
    private var shown = NOTHING

    /** The time of the last frame that was shown or skipped since the last seek. */
    private var decoded = NOTHING

    /** The frame after [decoded], if it has come out of the decoder already. */
    private var next = NONE
    private var nextTime = NOTHING
    private var outputEnded = false

    /** The latest keyframe that went into the decoder since the last seek. */
    private var keyframe = NOTHING
    private var inputEnded = false

    init {
        GLES30.glGenTextures(1, names, 0)
        texture = names[0]
        surfaceTexture = SurfaceTexture(texture)
        surfaceTexture.setOnFrameAvailableListener({ arrivals.release() }, events)
        surface = Surface(surfaceTexture)
        try {
            codec = file.startDecoder(surface)
        } catch (error: Exception) {
            releaseTexture()
            throw error
        }
    }

    /**
     * Puts the frame at exactly [timeUs] into [texture], or throws [VideoException].
     *
     * It stops early and returns false when [isWanted] does. [texture] then keeps its picture.
     */
    fun decode(timeUs: Long, isWanted: () -> Boolean = { true }): Boolean {
        if (timeUs == shown) return true
        try {
            // Going on is only possible forwards, and only pays if no keyframe is skipped.
            val nextInput = extractor.sampleTime
            val reached = maxOf(keyframe, nextInput)
            val goOn = decoded != NOTHING && timeUs > decoded && index.keyframeFor(timeUs) <= reached
            if (!goOn) seek(startFor(timeUs))
            if (!decodeUntil(timeUs, isWanted)) return false
            awaitPicture(timeUs)
            shown = timeUs
            return true
        } catch (error: IllegalStateException) {
            // MediaCodec reports most failures like this.
            throw VideoException(VideoException.DECODING, "The decoder failed at $timeUs", error)
        }
    }

    override fun close() {
        // The picture may still have to be drawn, and its memory goes away with the decoder. The layer
        // could then be black.
        GLES30.glFinish()
        codec.release()
        releaseTexture()
    }

    /**
     * HEVC decoders have to cope with starting at an open keyframe. For H.264 they do not: the
     * one in Android loses and damages frames from there on.
     */
    private fun startFor(timeUs: Long): Long =
        if (file.format.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_VIDEO_HEVC) {
            index.keyframeFor(timeUs)
        } else {
            index.closedKeyframeFor(timeUs)
        }

    private fun seek(keyframeUs: Long) {
        // With any other time, Android can choose a keyframe after the one that is needed.
        extractor.seekTo(keyframeUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        if (extractor.sampleTime != keyframeUs) fail("No keyframe at $keyframeUs but at ${extractor.sampleTime}")
        if (keyframe != NOTHING) codec.flush()
        decoded = NOTHING
        next = NONE
        outputEnded = false
        keyframe = NOTHING
        inputEnded = false
    }

    private fun decodeUntil(timeUs: Long, isWanted: () -> Boolean): Boolean {
        if (next == NONE) readNext()
        while (true) {
            if (!isWanted()) return false
            // Frames come out in display order, so the wanted one will not come any more.
            if (next == NONE || nextTime > timeUs) fail("There is no frame at $timeUs, only at $decoded")
            val buffer = next
            val found = nextTime == timeUs
            next = NONE
            decoded = nextTime
            if (!found) codec.releaseOutputBuffer(buffer, false)
            // Android's own decoders can announce a picture before they have finished writing it.
            // They have finished once the next one comes out.
            readNext()
            if (!found) continue
            codec.releaseOutputBuffer(buffer, true)
            return true
        }
    }

    /** Waits for the next frame to come out of the decoder. At the end there is [NONE]. */
    private fun readNext() {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MS)
        while (!outputEnded) {
            fillInput()
            val buffer = codec.dequeueOutputBuffer(output, WAIT_US)
            if (buffer < 0) {
                if (System.nanoTime() > deadline) fail("Waited too long after $decoded")
                continue
            }
            outputEnded = output.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            if (outputEnded && output.size == 0) {
                codec.releaseOutputBuffer(buffer, false)
            } else {
                next = buffer
                nextTime = output.presentationTimeUs
                return
            }
        }
    }

    private fun fillInput() {
        while (!inputEnded) {
            val buffer = codec.dequeueInputBuffer(0)
            if (buffer < 0) return
            val size = extractor.readSampleData(codec.getInputBuffer(buffer)!!, 0)
            if (size < 0) {
                codec.queueInputBuffer(buffer, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                inputEnded = true
            } else {
                val time = extractor.sampleTime
                if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) keyframe = time
                codec.queueInputBuffer(buffer, 0, size, time, 0)
                extractor.advance()
            }
        }
    }

    /** The texture's own time proves that this is the new picture and not an older one. */
    private fun awaitPicture(timeUs: Long) {
        do {
            if (!arrivals.tryAcquire(TIMEOUT_MS, TimeUnit.MILLISECONDS)) fail("The picture at $timeUs never arrived")
            surfaceTexture.updateTexImage()
        } while (surfaceTexture.timestamp != timeUs * 1000)
        surfaceTexture.getTransformMatrix(matrix)
    }

    private fun releaseTexture() {
        surface.release()
        surfaceTexture.release()
        GLES30.glDeleteTextures(1, names, 0)
        file.close()
    }

    private fun fail(message: String): Nothing = throw VideoException(VideoException.DECODING, message)

    companion object {
        private const val NOTHING = Long.MIN_VALUE
        private const val NONE = -1
        private const val WAIT_US = 5_000L
        private const val TIMEOUT_MS = 5_000L

        /**
         * Whether this phone shows [file] with the right colours. HDR has to be converted by the
         * decoder, which needs Android 12 and a decoder that can do it.
         */
        fun showsRightColors(file: VideoFile): Boolean {
            if (!file.isHdr) return true
            val texture = SurfaceTexture(false)
            val surface = Surface(texture)
            try {
                val codec = file.startDecoder(surface)
                try {
                    return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        codec.inputFormat.getInteger(MediaFormat.KEY_COLOR_TRANSFER_REQUEST, 0) == SDR
                } finally {
                    codec.release()
                }
            } finally {
                surface.release()
                texture.release()
            }
        }

        private const val SDR = MediaFormat.COLOR_TRANSFER_SDR_VIDEO

        private fun VideoFile.startDecoder(surface: Surface): MediaCodec {
            val wanted = MediaFormat(format)
            // The renderer turns the picture. If the decoder did it too, it would turn twice.
            wanted.setInteger(MediaFormat.KEY_ROTATION, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                wanted.setInteger(MediaFormat.KEY_ALLOW_FRAME_DROP, 0)
                if (isHdr) wanted.setInteger(MediaFormat.KEY_COLOR_TRANSFER_REQUEST, SDR)
            }
            val codec = try {
                MediaCodec.createByCodecName(decoder)
            } catch (error: IOException) {
                // This also happens when other decoders need all of the memory.
                throw VideoException(VideoException.UNSUPPORTED, "$decoder does not start", error)
            }
            try {
                codec.configure(wanted, surface, null, 0)
                codec.start()
                return codec
            } catch (error: Exception) {
                codec.release()
                if (error is IllegalStateException || error is IllegalArgumentException) {
                    throw VideoException(VideoException.UNSUPPORTED, "$decoder refused $wanted", error)
                }
                throw error
            }
        }
    }
}
