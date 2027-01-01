// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import io.github.gnsic.salep.core.Timebase
import java.io.Closeable
import java.io.FileDescriptor
import java.io.IOException
import java.nio.ByteBuffer

/** Writes encoded picture and sound into an MP4 file. */
class Mp4Writer(file: FileDescriptor, rotation: Int, private val timebase: Timebase) : Closeable {
    enum class Track { PICTURE, SOUND }

    private class Packet(val track: Track, val bytes: ByteBuffer, val timeUs: Long, val flags: Int)

    private val muxer = MediaMuxer(file, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).apply { setOrientationHint(rotation) }
    private val numbers = IntArray(Track.entries.size) { NONE }
    private val info = MediaCodec.BufferInfo()

    /** Nothing can be written before both formats are known, so the first packets wait. */
    private var waiting: ArrayList<Packet>? = ArrayList()
    private var bytes = 0L

    fun setFormat(track: Track, format: MediaFormat) = guarded {
        if (numbers[track.ordinal] != NONE) throw ExportException(ExportException.ENCODING, "The format changes to $format")
        if (track == Track.PICTURE) format.setInteger(TIME_SCALE, unitsPerSecond())
        numbers[track.ordinal] = muxer.addTrack(format)
        if (NONE in numbers) return@guarded
        muxer.start()
        val packets = waiting.orEmpty()
        waiting = null
        for (packet in packets) write(packet.track, packet.bytes, 0, packet.bytes.capacity(), packet.timeUs, packet.flags)
    }

    fun write(track: Track, data: ByteBuffer, offset: Int, size: Int, timeUs: Long, flags: Int) {
        val waiting = waiting
        if (waiting != null) {
            val copy = ByteBuffer.allocateDirect(size)
            copy.put(data.duplicate().apply { position(offset).limit(offset + size) })
            waiting += Packet(track, copy, timeUs, flags)
            return
        }
        info.set(offset, size, timeUs, flags)
        guarded { muxer.writeSampleData(numbers[track.ordinal], data, info) }
        bytes += size
    }

    /** Writes the tables. Without them, nothing can play the file. */
    fun finish() = guarded { muxer.stop() }

    override fun close() = try {
        muxer.release()
    } catch (_: IllegalStateException) {
        // After an export that failed, it cannot end the file either.
    }

    /**
     * With these, every frame is a whole number of units long. Android's own choice, 90,000, does not
     * fit every frame rate. It then rounds each frame, and after an hour at 59.94 fps the picture is
     * 0.7 seconds early.
     */
    private fun unitsPerSecond(): Int = if (timebase.den == 1) timebase.num * 1_000 else timebase.num

    private fun guarded(call: () -> Unit) = try {
        call()
    } catch (error: IllegalStateException) {
        // This is all that MediaMuxer says when it cannot write.
        if (bytes > LARGE) throw ExportException(ExportException.TOO_LARGE, "Stopped after $bytes bytes", error)
        throw IOException("Stopped after $bytes bytes", error)
    }

    private companion object {
        const val NONE = -1

        /** Android has always known this, but has no name for it. */
        const val TIME_SCALE = "time-scale"

        /** Android 10 gives up at 95 % of 4 GiB. */
        const val LARGE = 4_000_000_000L
    }
}
