// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.core

/**
 * Every call into Rust. Each function matches one in `rust/salep-jni/src/lib.rs`.
 *
 * All of them can be called from any thread, and throw [SalepCoreException] when Rust
 * refuses. JSON is UTF-8. Section 5 of `ARCHITECTURE.md` describes the values.
 */
object NativeCore {
    /** Stands for "no playhead" and "no clip" in [snap], and for "no track" in [assetAdd]. */
    const val NONE = -1L

    /** What [resolveVideo] returns. */
    const val VIDEO_GAP = 0
    const val VIDEO_PICTURE = 1
    const val VIDEO_MISSING = 2

    /** How many values [resolveVideo] writes. */
    const val VIDEO_VALUES = 9

    /** How many values [resolveAudio] writes for each segment. */
    const val AUDIO_VALUES = 4

    init {
        System.loadLibrary("salep_jni")
    }

    external fun coreVersion(): String

    external fun projectCreate(name: String, num: Int, den: Int, width: Int, height: Int): Long
    external fun projectOpen(json: ByteArray): Long
    external fun projectSerialize(project: Long): ByteArray
    external fun projectClose(project: Long)

    /**
     * Returns the new asset's ID. Unless [appendTo] is [NONE], a clip of the whole video also goes
     * at the end of that track, in the same undo step.
     */
    external fun assetAdd(project: Long, metaJson: ByteArray, timestampsUs: LongArray, appendTo: Long): Long
    external fun assetAttachIndex(project: Long, asset: Long, timestampsUs: LongArray)

    external fun apply(project: Long, commandJson: ByteArray): ByteArray
    external fun undo(project: Long): ByteArray
    external fun redo(project: Long): ByteArray
    external fun snapshot(project: Long): ByteArray

    external fun snap(
        project: Long,
        frame: Long,
        length: Long,
        playhead: Long,
        threshold: Long,
        excludeClip: Long,
    ): Long

    /** Fills [out] and returns one of the `VIDEO_` values. */
    external fun resolveVideo(project: Long, track: Long, frame: Long, out: LongArray): Int

    /** Returns the number of segments. If [out] is too small for them, it is not changed. */
    external fun resolveAudio(project: Long, track: Long, startFrame: Long, endFrame: Long, out: LongArray): Int

    external fun timecode(project: Long, frame: Long): String
}
