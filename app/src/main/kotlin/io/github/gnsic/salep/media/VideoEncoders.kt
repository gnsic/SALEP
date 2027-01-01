// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaCodecList
import android.media.MediaFormat
import io.github.gnsic.salep.core.Canvas

/**
 * How to encode a canvas with the encoder [codec]. When it [isTurned], the picture is stored a
 * quarter turn anticlockwise, and the file says that it has to be turned back.
 */
class Encoding(val codec: String, val width: Int, val height: Int, val isTurned: Boolean, val capabilities: CodecCapabilities)

/** What this phone can export. */
object VideoEncoders {
    fun canEncode(canvas: Canvas): Boolean = encodingFor(canvas) != null

    /**
     * Some encoders only take landscape sizes. Export then encodes the picture on its side, so a
     * size counts if it fits either way round.
     *
     * Reading the codec list is slow the first time, so do not call this on the main thread.
     */
    fun encodingFor(canvas: Canvas): Encoding? {
        val encoders = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { it.isEncoder && MediaFormat.MIMETYPE_VIDEO_AVC in it.supportedTypes }
            .map { it.name to it.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC) }
        for (isTurned in listOf(false, true)) {
            val (width, height) = if (isTurned) canvas.height to canvas.width else canvas.width to canvas.height
            for ((name, capabilities) in encoders) {
                if (capabilities.videoCapabilities?.isSizeSupported(width, height) == true) {
                    return Encoding(name, width, height, isTurned, capabilities)
                }
            }
        }
        return null
    }
}
