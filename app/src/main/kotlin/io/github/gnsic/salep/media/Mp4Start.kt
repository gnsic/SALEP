// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * When the first stored picture and the first stored sound of an MP4 or MOV file play, in
 * microseconds. [audioUs] is null without sound.
 *
 * Only the difference matters. Files keep it in edit lists, and Android 10 ignores those, so
 * reading it here gives the same answer on every phone.
 */
data class Mp4Start(val videoUs: Long, val audioUs: Long?) {
    /** A box is a length, a four-letter type and its contents. Most contents are more boxes. */
    private class Box(val type: Int, val contents: ByteBuffer)

    companion object {
        private const val HEADER_BYTES = 8L
        private const val LARGEST_TABLES = 256 shl 20

        /** Returns null if this is another kind of file, or a damaged one. */
        fun read(file: FileChannel): Mp4Start? =
            try {
                tables(file)?.let(::read)
            } catch (_: BufferUnderflowException) {
                null
            }

        private fun read(movie: ByteBuffer): Mp4Start? {
            val boxes = boxes(movie)
            val scale = boxes.find("mvhd")?.let(::timescale) ?: return null
            val tracks = boxes.filter { it.type == code("trak") }.map { boxes(it.contents) }
            val video = tracks.firstOrNull { handler(it) == code("vide") } ?: return null
            val audio = tracks.firstOrNull { handler(it) == code("soun") }
            return Mp4Start(start(video, scale) ?: return null, audio?.let { start(it, scale) ?: return null })
        }

        /** The time of the first stored sample of a track. */
        private fun start(track: List<Box>, movieScale: Long): Long? {
            val media = track.find("mdia")?.let(::boxes) ?: return null
            val scale = media.find("mdhd")?.let(::timescale) ?: return null
            val samples = media.find("minf")?.let(::boxes)?.find("stbl")?.let(::boxes) ?: return null

            // Frames that depend on later ones are shown some time after they are decoded.
            val offsets = samples.find("ctts")
            val shown = offsets?.takeIf { it.getInt(4) > 0 }?.getInt(12)?.toLong() ?: 0L

            // The edit list says how long to wait, and which moment of the media comes then.
            var wait = 0L
            var from = 0L
            track.find("edts")?.let(::boxes)?.find("elst")?.let { edits ->
                val isLong = edits.get().toInt() == 1
                edits.position(4)
                for (edit in 0 until edits.getInt()) {
                    val length = if (isLong) edits.getLong() else edits.getInt().toLong() and 0xFFFF_FFFFL
                    val time = if (isLong) edits.getLong() else edits.getInt().toLong()
                    edits.getInt() // The speed.
                    if (time >= 0) {
                        from = time
                        break
                    }
                    wait += length
                }
            }
            return Math.floorDiv(wait * 1_000_000, movieScale) + Math.floorDiv((shown - from) * 1_000_000, scale)
        }

        /** The contents of the `moov` box, which describes all tracks. */
        private fun tables(file: FileChannel): ByteBuffer? {
            var at = 0L
            while (at + HEADER_BYTES <= file.size()) {
                val header = file.bytes(at, minOf(2 * HEADER_BYTES, file.size() - at).toInt())
                val short = header.getInt().toLong() and 0xFFFF_FFFFL
                val type = header.getInt()
                val start = if (short == 1L) 2 * HEADER_BYTES else HEADER_BYTES
                val length = when (short) {
                    0L -> file.size() - at
                    1L -> header.getLong()
                    else -> short
                }
                if (length < start || length > file.size() - at) return null
                if (type == code("moov")) {
                    return if (length > LARGEST_TABLES) null else file.bytes(at + start, (length - start).toInt())
                }
                at += length
            }
            return null
        }

        private fun FileChannel.bytes(at: Long, count: Int): ByteBuffer {
            val bytes = ByteBuffer.allocate(count)
            while (bytes.hasRemaining()) if (read(bytes, at + bytes.position()) < 0) throw BufferUnderflowException()
            return bytes.flip() as ByteBuffer
        }

        private fun boxes(contents: ByteBuffer): List<Box> = buildList {
            val rest = contents.duplicate()
            while (rest.remaining() >= HEADER_BYTES) {
                val length = rest.getInt() - HEADER_BYTES.toInt()
                val type = rest.getInt()
                if (length < 0 || length > rest.remaining()) throw BufferUnderflowException()
                add(Box(type, (rest.slice().limit(length) as ByteBuffer).slice()))
                rest.position(rest.position() + length)
            }
        }

        private fun List<Box>.find(type: String): ByteBuffer? = firstOrNull { it.type == code(type) }?.contents

        private fun handler(track: List<Box>): Int? =
            track.find("mdia")?.let(::boxes)?.find("hdlr")?.let { it.position(8) as ByteBuffer }?.getInt()

        /** How many units of time are in a second. */
        private fun timescale(header: ByteBuffer): Long? {
            // Version 1 has 64-bit dates in front of it.
            header.position(if (header.get(0).toInt() == 1) 20 else 12)
            return (header.getInt().toLong() and 0xFFFF_FFFFL).takeIf { it > 0 }
        }

        private fun code(type: String): Int = type.fold(0) { code, letter -> (code shl 8) or letter.code }
    }
}
