// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.media.MediaCodec
import android.media.MediaMuxer
import android.net.Uri
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Measures how long an import takes. CI prints the numbers. There is no limit, because they
 * depend on the machine.
 *
 * The files were just written, so they are still in memory. A phone also has to read its storage.
 */
class IndexSpeedTest {
    @Test
    fun measure() {
        val perFrame = msToRead(frames = 18_000, frameBytes = 1_000) / 18_000.0
        val large = msToRead(frames = 600, frameBytes = 208_000)
        val perMegabyte = (large - 600 * perFrame).coerceAtLeast(0.0) / (600 * 0.208)
        // Ten minutes at 30 fps and 50 Mbit/s, which is what phones use for 4K.
        val seconds = (18_000 * perFrame + 3_750 * perMegabyte) / 1000
        Log.i(
            "SalepTest",
            "Indexing takes %.3f ms per frame and %.2f ms per MB: %.1f s for 10 minutes of 4K"
                .format(perFrame, perMegabyte, seconds),
        )
    }

    private fun msToRead(frames: Int, frameBytes: Int): Double {
        val file = File(Fixtures.context.cacheDir, "speed.mp4")
        try {
            write(file, frames, frameBytes)
            val started = System.nanoTime()
            val info = VideoFile.open(Fixtures.context, Uri.fromFile(file)).use { it.read() }
            val ms = (System.nanoTime() - started) / 1e6
            assertEquals(frames, info.index.times.size)
            Log.i("SalepTest", "Read $frames frames, ${file.length() / 1_000_000} MB, in ${ms.toInt()} ms")
            return ms
        } finally {
            file.delete()
        }
    }

    /** A file with the right structure. Its pictures mean nothing, because an import does not decode them. */
    private fun write(file: File, frames: Int, frameBytes: Int) {
        val format = VideoFile.open(Fixtures.context, Fixtures.uri("cfr")).use { it.format }
        val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val track = muxer.addTrack(format)
        muxer.start()
        val picture = ByteBuffer.allocateDirect(frameBytes)
        while (picture.hasRemaining()) picture.put(0x55)
        // The start of a keyframe in H.264.
        byteArrayOf(0, 0, 0, 1, 0x65).forEachIndexed { at, byte -> picture.put(at, byte) }
        val info = MediaCodec.BufferInfo()
        for (frame in 0 until frames) {
            val flags = if (frame % 30 == 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            info.set(0, frameBytes, frame * 1_000_000L / 30, flags)
            muxer.writeSampleData(track, picture, info)
        }
        muxer.stop()
        muxer.release()
    }
}
