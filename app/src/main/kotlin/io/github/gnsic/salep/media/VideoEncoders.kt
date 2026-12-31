// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.media.MediaCodecList
import android.media.MediaFormat
import io.github.gnsic.salep.core.Canvas

/** What this phone can export. */
object VideoEncoders {
    /**
     * Some encoders only take landscape sizes. Export then encodes the picture on its side and
     * marks the file as rotated, so a size counts if it fits either way round.
     *
     * Reading the codec list is slow the first time, so do not call this on the main thread.
     */
    fun canEncode(canvas: Canvas): Boolean =
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { codec ->
            codec.isEncoder && MediaFormat.MIMETYPE_VIDEO_AVC in codec.supportedTypes &&
                codec.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).videoCapabilities?.let {
                    it.isSizeSupported(canvas.width, canvas.height) || it.isSizeSupported(canvas.height, canvas.width)
                } == true
        }
}
