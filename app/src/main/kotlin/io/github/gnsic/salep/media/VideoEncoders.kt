// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.media.MediaCodecInfo
import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import io.github.gnsic.salep.core.Canvas

/**
 * How to encode a canvas with the encoder [codec]. When it [isTurned], the picture is stored a
 * quarter turn anticlockwise, and the file says that it has to be turned back.
 */
class Encoding(private val info: MediaCodecInfo, val width: Int, val height: Int, val isTurned: Boolean) {
    val codec: String get() = info.name
    val capabilities: CodecCapabilities get() = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)

    /**
     * The colour standard that the encoder really uses. Android's own encoder always used BT.601
     * before Android 13, whatever it was asked for. Phones need it for sizes that their own does not
     * support. With any other label, its colours would look wrong.
     */
    val colorStandard: Int
        get() = if (!info.isVendor && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            MediaFormat.COLOR_STANDARD_BT601_NTSC
        } else {
            MediaFormat.COLOR_STANDARD_BT709
        }
}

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
        for (isTurned in listOf(false, true)) {
            val (width, height) = if (isTurned) canvas.height to canvas.width else canvas.width to canvas.height
            for (encoder in encoders) {
                val encoding = Encoding(encoder, width, height, isTurned)
                if (encoding.capabilities.videoCapabilities?.isSizeSupported(width, height) == true) return encoding
            }
        }
        return null
    }
}
