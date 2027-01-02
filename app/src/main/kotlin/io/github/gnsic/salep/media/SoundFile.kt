// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.content.Context
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import io.github.gnsic.salep.media.VideoFile.Companion.mime
import io.github.gnsic.salep.media.VideoFile.Companion.tracks
import java.io.FileInputStream
import org.json.JSONObject

/** Everything an import needs to know about a file with sound. */
class SoundInfo(private val uri: Uri, private val name: String, private val durationUs: Long, private val originUs: Long) {
    /** In the form `NativeCore.assetAdd` expects. */
    fun toJson(): JSONObject = JSONObject()
        .put("kind", "audio")
        .put("uri", uri.toString())
        .put("name", name)
        .put("durationUs", durationUs)
        .put("audioOriginUs", originUs)
}

/** Reads files that are on a layer for sound. [SoundReader] plays them. */
object SoundFile {
    /**
     * Reads the time of every packet, because some files name a wrong length.
     *
     * [onPacket] can throw to stop early. Throws [VideoException] if there is no sound that this phone
     * can play.
     */
    fun read(context: Context, uri: Uri, onPacket: () -> Unit = {}): SoundInfo {
        val extractor = VideoFile.extractorFor(context, uri)
        try {
            val (track, format) = extractor.tracks().firstOrNull { (_, format) -> format.mime.startsWith("audio/") }
                ?: throw VideoException(VideoException.NO_SOUND, "No sound in $uri")
            if (MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(format) == null) {
                throw VideoException(VideoException.UNSUPPORTED_FILE, "No decoder for $format")
            }
            extractor.selectTrack(track)
            val originUs = origin(context, uri, extractor)
            val lengthUs = length(extractor, format, onPacket)
            // What comes before the start is stored, but not heard.
            return SoundInfo(uri, displayName(context, uri), lengthUs + minOf(originUs, 0), originUs)
        } finally {
            extractor.release()
        }
    }

    /** When the first stored sample is heard. It is negative if the start is not meant to be heard. */
    private fun origin(context: Context, uri: Uri, extractor: MediaExtractor): Long {
        val start = context.contentResolver.openFileDescriptor(uri, "r")?.use { file ->
            FileInputStream(file.fileDescriptor).channel.let(Mp4Start::read)
        }
        return start?.audioUs ?: maxOf(extractor.sampleTime, 0)
    }

    private fun length(extractor: MediaExtractor, format: MediaFormat, onPacket: () -> Unit): Long {
        val firstUs = extractor.sampleTime
        var lastUs = firstUs
        var packets = 0
        while (extractor.sampleTrackIndex >= 0) {
            lastUs = extractor.sampleTime
            packets++
            onPacket()
            extractor.advance()
        }
        if (packets == 0) throw VideoException(VideoException.NO_SOUND, "No sound in $format")
        val claimedUs = format.getLong(MediaFormat.KEY_DURATION, 0)
        val spanUs = lastUs - firstUs
        val packetUs = if (packets > 1) spanUs / (packets - 1) else return claimedUs
        // The last packet can be shorter than the others, which only the file knows.
        return if (claimedUs > spanUs && claimedUs <= spanUs + 2 * packetUs) claimedUs else spanUs + packetUs
    }
}
