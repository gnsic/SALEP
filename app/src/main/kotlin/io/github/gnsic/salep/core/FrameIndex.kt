// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.core

import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer

/**
 * When each frame of a video is shown, in microseconds and exactly as the file says.
 *
 * [times] are in file order, which is not display order when there are B-frames. [keyTimes]
 * are the keyframes, in ascending order.
 */
class FrameIndex(val times: LongArray, val keyTimes: LongArray) {
    /**
     * Whether each keyframe is open: a frame that is shown before it is stored after it, and
     * needs the group before.
     */
    private val isOpen = BooleanArray(keyTimes.size).also { open ->
        var earliest = Long.MAX_VALUE
        for (at in times.indices.reversed()) {
            val time = times[at]
            val key = keyTimes.binarySearch(time)
            if (key >= 0) open[key] = earliest < time
            earliest = minOf(earliest, time)
        }
    }

    /** The last keyframe at or before [timeUs], or the first one if there is none. */
    fun keyframeFor(timeUs: Long): Long = keyTimes[position(timeUs)]

    /** The last keyframe at or before [timeUs] that is not open. */
    fun closedKeyframeFor(timeUs: Long): Long {
        var key = position(timeUs)
        while (key > 0 && isOpen[key]) key--
        return keyTimes[key]
    }

    private fun position(timeUs: Long): Int {
        val found = keyTimes.binarySearch(timeUs)
        // For a missing value, this is -(position of the next larger one) - 1.
        return if (found >= 0) found else maxOf(-found - 2, 0)
    }

    fun toBytes(): ByteArray {
        val bytes = ByteBuffer.allocate(HEADER_BYTES + (times.size + keyTimes.size) * Long.SIZE_BYTES)
        bytes.putInt(VERSION).putInt(times.size).putInt(keyTimes.size)
        times.forEach(bytes::putLong)
        keyTimes.forEach(bytes::putLong)
        return bytes.array()
    }

    companion object {
        private const val VERSION = 1
        private const val HEADER_BYTES = 3 * Int.SIZE_BYTES

        /** Throws [IOException] unless this is a complete index. */
        fun read(input: InputStream): FrameIndex {
            val bytes = ByteBuffer.wrap(input.readBytes())
            if (bytes.remaining() < HEADER_BYTES || bytes.getInt() != VERSION) throw IOException("Not an index")
            val (times, keys) = bytes.getInt() to bytes.getInt()
            val complete = times > 0 && keys > 0 &&
                bytes.remaining().toLong() == (times.toLong() + keys) * Long.SIZE_BYTES
            if (!complete) throw IOException("The index is incomplete")
            return FrameIndex(LongArray(times) { bytes.getLong() }, LongArray(keys) { bytes.getLong() })
        }
    }
}
