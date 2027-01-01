// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.media.AudioFormat
import java.nio.ByteBuffer

/** How a decoder writes sound: interleaved samples of [channels] channels. */
class Pcm(val encoding: Int, val channels: Int) {
    private val sampleBytes = when (encoding) {
        AudioFormat.ENCODING_PCM_16BIT -> 2
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
        AudioFormat.ENCODING_PCM_32BIT, AudioFormat.ENCODING_PCM_FLOAT -> 4
        else -> throw VideoException(VideoException.UNSUPPORTED, "Sound encoding $encoding")
    }

    /** How loud each channel is on the left and on the right. */
    private val left = FloatArray(channels)
    private val right = FloatArray(channels)

    init {
        if (channels < 1) throw VideoException(VideoException.UNSUPPORTED, "$channels channels")
        when (channels) {
            1 -> {
                left[0] = 1f
                right[0] = 1f
            }
            // Android's order is front left, front right, centre, bass, then pairs of left and right.
            // With four channels there are only pairs.
            else -> for (channel in 0 until channels) {
                val isPair = channels == 4 || channel < 2
                when {
                    channels > 4 && channel == 3 && channels != 5 -> Unit // Stereo leaves out the bass channel.
                    !isPair && channel == 2 -> {
                        left[channel] = SIDE
                        right[channel] = SIDE
                    }
                    else -> {
                        val isLeft = if (channels == 5 && channel > 2) channel == 3 else channel % 2 == 0
                        (if (isLeft) left else right)[channel] = if (channel < 2) 1f else SIDE
                    }
                }
            }
        }
        // All channels at full volume together must not be too loud.
        val loudest = left.sum()
        for (channel in 0 until channels) {
            left[channel] /= loudest
            right[channel] /= loudest
        }
    }

    fun samplesIn(bytes: Int): Int = bytes / (sampleBytes * channels)

    /**
     * Writes [count] samples of [from] as stereo into [to], from its sample [at] on. The first one
     * is [skip] samples after the position of [from].
     */
    fun toStereo(from: ByteBuffer, skip: Int, count: Int, to: FloatArray, at: Int) {
        val frameBytes = sampleBytes * channels
        var byte = from.position() + skip * frameBytes
        for (sample in at until at + count) {
            var l = 0f
            var r = 0f
            for (channel in 0 until channels) {
                val value = read(from, byte)
                l += value * left[channel]
                r += value * right[channel]
                byte += sampleBytes
            }
            to[sample * 2] = l
            to[sample * 2 + 1] = r
        }
    }

    private fun read(from: ByteBuffer, byte: Int): Float = when (encoding) {
        AudioFormat.ENCODING_PCM_16BIT -> from.getShort(byte) / 32_768f
        AudioFormat.ENCODING_PCM_FLOAT -> from.getFloat(byte)
        AudioFormat.ENCODING_PCM_32BIT -> from.getInt(byte) / 2_147_483_648f
        else -> ((from.get(byte + 2).toInt() shl 16) or (from.getShort(byte).toInt() and 0xFFFF)) / 8_388_608f
    }

    private companion object {
        /** The usual volume of the centre and the surround channels in stereo: 3 dB down. */
        const val SIDE = 0.7071f
    }
}
