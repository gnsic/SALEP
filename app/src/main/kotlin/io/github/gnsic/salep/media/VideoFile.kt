// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.content.Context
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.provider.OpenableColumns
import io.github.gnsic.salep.core.FrameIndex
import java.io.Closeable
import java.io.FileInputStream
import java.io.IOException
import org.json.JSONObject

/** A video, an image or a sound cannot be used. [code] says why, in the same way as a code from Rust. */
class VideoException(val code: String, message: String, cause: Throwable? = null) : IOException(message, cause) {
    companion object {
        /** The file is gone, is not a video container, or may no longer be read. */
        const val UNREADABLE = "videoUnreadable"
        const val NO_VIDEO = "noVideo"
        const val NO_SOUND = "noAudio"

        /** Like [UNSUPPORTED], for an image or a sound. */
        const val UNSUPPORTED_FILE = "unsupportedFile"

        /** The phone has no decoder for it. */
        const val UNSUPPORTED = "videoUnsupported"

        /** The decoder failed, or gave different frames than the index has. */
        const val DECODING = "videoDecoding"
    }
}

/** Everything an import needs to know about a video. */
class VideoInfo(
    val index: FrameIndex,
    val isHdr: Boolean,
    private val uri: Uri,
    private val name: String,
    private val durationUs: Long,
    private val audioOriginUs: Long?,
    private val width: Int,
    private val height: Int,
    private val rotation: Int,
) {
    /** In the form `NativeCore.assetAdd` expects. */
    fun toJson(): JSONObject = JSONObject()
        .put("uri", uri.toString())
        .put("name", name)
        .put("durationUs", durationUs)
        .put("audioOriginUs", audioOriginUs ?: JSONObject.NULL)
        .put("width", width)
        .put("height", height)
        .put("rotation", rotation)
}

/** An open video file, with its first playable video track selected. */
class VideoFile private constructor(
    private val context: Context,
    private val uri: Uri,
    val extractor: MediaExtractor,
    val format: MediaFormat,
    val decoder: String,
) : Closeable {
    /** Whether the brightness curve is one of the two that HDR video uses. */
    val isHdr: Boolean
        get() = format.getInteger(MediaFormat.KEY_COLOR_TRANSFER, 0).let {
            it == MediaFormat.COLOR_TRANSFER_HLG || it == MediaFormat.COLOR_TRANSFER_ST2084
        }

    override fun close() = extractor.release()

    /**
     * Reads the time of every frame. This can take a while for a long video.
     *
     * [onProgress] gets a share from 0 to 1. It can throw to stop early.
     */
    fun read(onProgress: (Float) -> Unit = {}): VideoInfo {
        val claimedUs = format.getLong(MediaFormat.KEY_DURATION, 0)
        val times = LongList()
        val keyTimes = LongList()
        extractor.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        while (extractor.sampleTrackIndex >= 0) {
            val time = extractor.sampleTime
            times.add(time)
            if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) keyTimes.add(time)
            if (times.size % PROGRESS_FRAMES == 0) {
                onProgress(if (claimedUs > 0) (time.toFloat() / claimedUs).coerceIn(0f, 1f) else 0f)
            }
            extractor.advance()
        }
        if (times.size == 0 || keyTimes.size == 0) throw VideoException(VideoException.NO_VIDEO, "No frames in $uri")
        val all = times.toArray()
        val spanUs = all.max() - all.min()
        // Some files give no length, or one that ends before the last frame starts.
        val lastFrameUs = if (all.size > 1) spanUs / (all.size - 1) else 1_000_000L / 30
        return VideoInfo(
            index = FrameIndex(all, keyTimes.toArray().apply { sort() }),
            isHdr = isHdr,
            uri = uri,
            name = displayName(context, uri),
            durationUs = if (claimedUs > spanUs) claimedUs else spanUs + lastFrameUs,
            audioOriginUs = audioOrigin(firstUs = times[0]),
            width = format.getInteger(MediaFormat.KEY_WIDTH),
            height = format.getInteger(MediaFormat.KEY_HEIGHT),
            rotation = format.getInteger(MediaFormat.KEY_ROTATION, 0),
        )
    }

    /**
     * The time of the first stored sound, on the same clock as the frame times. [firstUs] is
     * the time of the first stored frame.
     */
    private fun audioOrigin(firstUs: Long): Long? {
        val start = context.contentResolver.openFileDescriptor(uri, "r")?.use { file ->
            FileInputStream(file.fileDescriptor).channel.let(Mp4Start::read)
        }
        val videoUs = start?.videoUs
        if (videoUs != null) return start.audioUs?.let { firstUs + it - videoUs }
        // Other kinds of file have no edit lists.
        return firstAudioTime()
    }

    private fun firstAudioTime(): Long? = extractorFor(context, uri).run {
        try {
            val track = tracks().firstOrNull { (_, format) -> format.mime.startsWith("audio/") } ?: return null
            selectTrack(track.first)
            if (sampleTrackIndex >= 0) sampleTime else null
        } finally {
            release()
        }
    }

    companion object {
        private const val PROGRESS_FRAMES = 64

        fun open(context: Context, uri: Uri): VideoFile {
            val extractor = extractorFor(context, uri)
            try {
                val videos = extractor.tracks().filter { (_, format) -> format.mime.startsWith("video/") }
                if (videos.isEmpty()) throw VideoException(VideoException.NO_VIDEO, "No video track in $uri")
                // Some HDR files have a second video track, for phones that cannot play the first.
                for ((track, format) in videos) {
                    val decoder = decoderFor(format) ?: continue
                    extractor.selectTrack(track)
                    return VideoFile(context, uri, extractor, format, decoder)
                }
                throw VideoException(VideoException.UNSUPPORTED, "No decoder for ${videos.first().second}")
            } catch (error: Exception) {
                extractor.release()
                throw error
            }
        }

        private fun decoderFor(format: MediaFormat): String? {
            // A frame rate that is too high for playback can still be decoded, only slower.
            val wanted = MediaFormat(format).apply { removeKey(MediaFormat.KEY_FRAME_RATE) }
            return MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(wanted)
        }

        internal fun extractorFor(context: Context, uri: Uri): MediaExtractor {
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(context, uri, null)
                return extractor
            } catch (error: Exception) {
                extractor.release()
                if (error is IOException || error is SecurityException || error is IllegalArgumentException) {
                    throw VideoException(VideoException.UNREADABLE, "Cannot read $uri", error)
                }
                throw error
            }
        }

        internal fun MediaExtractor.tracks(): List<Pair<Int, MediaFormat>> =
            (0 until trackCount).map { it to getTrackFormat(it) }

        internal val MediaFormat.mime: String get() = getString(MediaFormat.KEY_MIME).orEmpty()
    }
}

/** The name that the app that keeps the file shows for it. */
internal fun displayName(context: Context, uri: Uri): String {
    val columns = arrayOf(OpenableColumns.DISPLAY_NAME)
    val shown = context.contentResolver.query(uri, columns, null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    }
    return shown ?: uri.lastPathSegment ?: uri.toString()
}

/** Grows like a list, without an object for every number. A long video has 200,000 frames. */
private class LongList {
    private var values = LongArray(1024)
    var size = 0
        private set

    operator fun get(at: Int): Long = values[at]

    fun add(value: Long) {
        if (size == values.size) values = values.copyOf(size * 2)
        values[size++] = value
    }

    fun toArray(): LongArray = values.copyOf(size)
}
