// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.core

/**
 * Every call into Rust. Each function matches one in `rust/salep-jni/src/lib.rs`.
 *
 * All of them can be called from any thread, and throw [SalepCoreException] when Rust
 * refuses. JSON is UTF-8. Section 5 of `ARCHITECTURE.md` describes the values.
 */
object NativeCore {
    /** Stands for "no playhead" in [snap] and [drag], "no clip" in [snap], and "no track" in [assetAdd]. */
    const val NONE = -1L

    /** Stands for "the highest layer that is free, or a new one" in [assetAdd]. */
    const val LAYER = -2L

    /** What [resolveVideo] returns. */
    const val VIDEO_GAP = 0
    const val VIDEO_PICTURE = 1
    const val VIDEO_MISSING = 2
    const val VIDEO_IMAGE = 3
    const val VIDEO_TEXT = 4

    /** How many values [resolveVideo] writes. */
    const val VIDEO_VALUES = 9

    /** How many values [resolveAudio] writes for each segment. */
    const val AUDIO_VALUES = 4

    /** What a finger holds in [drag]: the whole clip, its first frame, or its end. */
    const val GRIP_CLIP = 0
    const val GRIP_START = 1
    const val GRIP_END = 2

    /** How many values [drag] and [place] write: start, length, and frames skipped in the media. */
    const val SPAN_VALUES = 3

    /** How many values [filmstrip] writes for each thumbnail. */
    const val THUMBNAIL_VALUES = 4

    /** How many values [movePicture] writes: offset across, offset down and scale, and then the rectangle. */
    const val PICTURE_VALUES = 7

    init {
        System.loadLibrary("salep_jni")
    }

    external fun coreVersion(): String

    external fun projectCreate(name: String, num: Int, den: Int, width: Int, height: Int): Long
    external fun projectOpen(json: ByteArray): Long
    external fun projectSerialize(project: Long): ByteArray
    external fun projectClose(project: Long)

    /**
     * Returns the new asset's ID. Unless [track] is [NONE], a clip of it also goes where [place] says
     * for [frame], in the same undo step. With [LAYER], it starts at [frame] on a layer that Rust chooses.
     *
     * Only a video has [timestampsUs]. For an image or sound they are empty.
     */
    external fun assetAdd(
        project: Long,
        metaJson: ByteArray,
        timestampsUs: LongArray,
        track: Long,
        frame: Long,
    ): Long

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

    /**
     * Where a clip would be if the finger that drags it let go at [frame]. Fills [out] with that,
     * and returns the frame to put in the matching command, which then never fails.
     */
    external fun drag(
        project: Long,
        clip: Long,
        grip: Int,
        frame: Long,
        playhead: Long,
        threshold: Long,
        out: LongArray,
    ): Long

    /** Fills [out] with where a new clip of [asset] goes when the playhead is at [frame]. */
    external fun place(project: Long, track: Long, asset: Long, frame: Long, out: LongArray)

    /**
     * Finds the thumbnails of a clip between two timeline frames. Each stands for the smallest
     * power of two of frames that is at least [atLeast]. The clip may be one that is being dragged.
     *
     * Returns how many there are. If [out] is too small for them, it is not changed.
     */
    external fun filmstrip(
        project: Long,
        asset: Long,
        start: Long,
        length: Long,
        sourceIn: Long,
        from: Long,
        to: Long,
        atLeast: Long,
        out: LongArray,
    ): Int

    /** The smallest round number of frames between two ruler marks that is at least [atLeast]. */
    external fun rulerStep(project: Long, atLeast: Long): Long

    /** Fills [out] and returns one of the `VIDEO_` values. */
    external fun resolveVideo(project: Long, track: Long, frame: Long, out: LongArray): Int

    /** The ID of the lowest track that has to be drawn at [frame]. Videos can hide all that is below. */
    external fun lowestVisible(project: Long, frame: Long): Long

    /**
     * Fills [out] with where the picture of a clip goes when fingers move it by [dx] and [dy] and make
     * it [zoom] millionths as large. It snaps to the middle and the edges of the canvas if they are
     * within [threshold]. All distances are in 1/256 canvas pixels.
     */
    external fun movePicture(
        project: Long,
        clip: Long,
        dx: Long,
        dy: Long,
        zoom: Long,
        threshold: Long,
        out: LongArray,
    )

    /** Returns the number of segments. If [out] is too small for them, it is not changed. */
    external fun resolveAudio(project: Long, track: Long, startFrame: Long, endFrame: Long, out: LongArray): Int

    /** The first audio sample of [frame]. Samples count from the start of the timeline. */
    external fun sampleAt(project: Long, frame: Long): Long

    /** The frame to show while [sample] is heard. */
    external fun frameAtSample(project: Long, sample: Long): Long

    /**
     * Counts [frame] of one frame rate in another: the nearest one, rounded like the cuts when a
     * project changes its frame rate.
     */
    external fun frameFrom(fromNum: Int, fromDen: Int, toNum: Int, toDen: Int, frame: Long): Long

    external fun timecode(project: Long, frame: Long): String
}
