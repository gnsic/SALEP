// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.core

import java.io.Closeable
import org.json.JSONArray
import org.json.JSONObject

/** The size of the finished picture, in pixels. */
data class Canvas(val width: Int, val height: Int)

/** What a layer holds. [code] is its name in Rust. */
enum class TrackKind(internal val code: String) {
    VIDEO("video"),
    IMAGE("image"),
    AUDIO("audio"),
    TEXT("text"),
    ;

    /** Whether the volume of the layer matters. */
    val hasSound: Boolean get() = this == VIDEO || this == AUDIO
}

/** A layer: clips of one kind, from first to last. [volume] is in percent. */
data class Track(val id: Long, val kind: TrackKind, val volume: Int, val clips: List<Clip>) {
    fun clipAt(frame: Long): Clip? = clips.firstOrNull { frame in it.start until it.end }
}

/** The fonts that every phone has. [code] is the name in Rust. */
enum class Font(internal val code: String) {
    SANS("sans"),
    BOLD("bold"),
    SERIF("serif"),
    MONO("mono"),
    CONDENSED("condensed"),
    CURSIVE("cursive"),
}

/** Where the lines of a text begin or end. [code] is the name in Rust. */
enum class Align(internal val code: String) { LEFT("left"), CENTER("center"), RIGHT("right") }

/** What a text clip says. [size] is in millionths of the canvas's shorter side, and [color] is RGB. */
data class Text(val text: String, val font: Font, val size: Int, val color: Int, val align: Align)

/** Where a picture goes. Offsets are in millionths of the canvas, and [scale] in millionths. */
data class Placement(val fills: Boolean, val offsetX: Int, val offsetY: Int, val scale: Int) {
    companion object {
        /** In the middle of the canvas, as large as fits, or so large that it covers all of it. */
        fun middle(fills: Boolean) = Placement(fills, 0, 0, 1_000_000)
    }
}

/** Where fingers move the picture of a [clip]. [rect] is its left, top, width and height in 1/256 pixels. */
class PictureMove(val clip: Long, val placement: Placement, val rect: LongArray)

/**
 * Imported media. Without its index, [hasIndex] is false and nothing can be shown from it.
 *
 * [width] and [height] are those of the upright picture. [rotation] is the clockwise turn that
 * makes the stored picture upright.
 */
data class Asset(
    val id: Long,
    /** The layers it can be on. */
    val kind: TrackKind,
    val uri: String,
    val name: String,
    val hasIndex: Boolean,
    val width: Int,
    val height: Int,
    val rotation: Int,
)

/**
 * Part of an asset on the timeline, or a [text], which has no asset. [sourceIn] is how many frames of
 * the asset are skipped first.
 */
data class Clip(
    val id: Long,
    val asset: Long,
    val start: Long,
    val length: Long,
    val sourceIn: Long,
    val placement: Placement,
    val text: Text? = null,
) {
    val fills: Boolean get() = placement.fills

    /** The first frame after it. */
    val end: Long get() = start + length
}

/** The part of a clip that a finger holds: all of it, its first frame, or its end. */
enum class Grip(internal val code: Int) {
    CLIP(NativeCore.GRIP_CLIP),
    START(NativeCore.GRIP_START),
    END(NativeCore.GRIP_END),
}

/** Where a dragged clip would be if the finger let go now. [to] is the frame for [Command.drop]. */
class Landing(val to: Long, val clip: Clip)

/**
 * A picture in the filmstrip of a clip. It stands for the timeline frames from [start] up to but
 * not including [end], and shows the first of them.
 */
data class Thumbnail(
    val asset: Long,
    val start: Long,
    val end: Long,
    val sourceFrame: Long,
    val timeUs: Long,
)

/** What the screen shows about a project. Rust works out all of it. */
data class ProjectState(
    val name: String,
    val canvas: Canvas,
    val timebase: Timebase,
    val length: Long,
    val revision: Long,
    val canUndo: Boolean,
    val canRedo: Boolean,
    /** Whether undo or redo changes the frame rate, and with it all frame numbers. */
    val undoChangesRate: Boolean,
    val redoChangesRate: Boolean,
    val assets: List<Asset>,
    /** The layers, lowest first. Sound is below all pictures. */
    val tracks: List<Track>,
) {
    /** The lowest layer with video. "Add video" works on this one. */
    val main: Track = tracks.first { it.kind == TrackKind.VIDEO }
    val track: Long get() = main.id
    val clips: List<Clip> get() = main.clips

    /** Playback calls this for every frame, so it makes no iterator. */
    fun asset(id: Long): Asset? {
        for (at in assets.indices) if (assets[at].id == id) return assets[at]
        return null
    }

    /** The clip of the main layer at [frame]. */
    fun clipAt(frame: Long): Clip? = main.clipAt(frame)

    /** The layer that [clip] is on. */
    fun trackOf(clip: Long?): Track? = tracks.firstOrNull { track -> track.clips.any { it.id == clip } }

    /** A clip on any layer. */
    fun clip(id: Long?): Clip? = trackOf(id)?.clips?.first { it.id == id }

    internal companion object {
        fun parse(json: ByteArray): ProjectState {
            val state = JSONObject(json.decodeToString())
            val project = state.getJSONObject("project")
            val canvas = project.getJSONObject("canvas")
            val rate = project.getJSONObject("timebase").let { it.getInt("num") to it.getInt("den") }
            val media = state.getJSONArray("media").objects().associateBy { it.getLong("asset") }
            return ProjectState(
                name = project.getString("name"),
                canvas = Canvas(canvas.getInt("width"), canvas.getInt("height")),
                timebase = Timebase.entries.first { it.num to it.den == rate },
                length = state.getLong("length"),
                revision = state.getLong("revision"),
                canUndo = state.getBoolean("canUndo"),
                canRedo = state.getBoolean("canRedo"),
                undoChangesRate = state.getBoolean("undoChangesRate"),
                redoChangesRate = state.getBoolean("redoChangesRate"),
                assets = project.getJSONArray("assets").objects().map {
                    val id = it.getLong("id")
                    val more = media.getValue(id)
                    Asset(
                        id, kind(it.optString("kind", TrackKind.VIDEO.code)), it.getString("uri"), it.getString("name"), more.getBoolean("hasIndex"),
                        more.getInt("width"), more.getInt("height"), it.getInt("rotation"),
                    )
                },
                tracks = project.getJSONArray("tracks").objects().map {
                    Track(
                        it.getLong("id"), kind(it.getString("kind")), it.optInt("volume", 100),
                        it.getJSONArray("clips").objects().map(::clip),
                    )
                },
            )
        }

        private fun kind(code: String) = TrackKind.entries.first { it.code == code }

        private fun clip(json: JSONObject) = Clip(
            id = json.getLong("id"),
            asset = json.optLong("asset"),
            start = json.getLong("start"),
            length = json.getLong("length"),
            sourceIn = json.getLong("sourceIn"),
            placement = json.getJSONObject("placement").let {
                Placement(it.getString("mode") == Command.FILL, it.getInt("offsetX"), it.getInt("offsetY"), it.getInt("scale"))
            },
            text = json.optJSONObject("text")?.let(::text),
        )

        private fun text(json: JSONObject) = Text(
            text = json.getString("text"),
            font = json.getString("font").let { code -> Font.entries.first { it.code == code } },
            size = json.getInt("size"),
            color = json.getInt("color"),
            align = json.getString("align").let { code -> Align.entries.first { it.code == code } },
        )

        private fun JSONArray.objects(): List<JSONObject> = (0 until length()).map(::getJSONObject)
    }
}

/** The edits a screen can ask for. */
object Command {
    fun setCanvas(canvas: Canvas): JSONObject =
        JSONObject().put("type", "setCanvas").put("width", canvas.width).put("height", canvas.height)

    /** Moves every cut to the nearest frame of another frame rate. */
    fun setTimebase(timebase: Timebase): JSONObject =
        JSONObject().put("type", "setTimebase").put("num", timebase.num).put("den", timebase.den)

    fun rename(name: String): JSONObject = JSONObject().put("type", "rename").put("name", name)

    /** Shows the whole picture in the middle of the canvas, or covers the canvas with it. */
    fun setPlacement(clip: Long, fills: Boolean): JSONObject = setPlacement(clip, Placement.middle(fills))

    fun setPlacement(clip: Long, placement: Placement): JSONObject = onClip("setPlacement", clip).put(
        "placement",
        JSONObject()
            .put("mode", if (placement.fills) FILL else FIT)
            .put("offsetX", placement.offsetX)
            .put("offsetY", placement.offsetY)
            .put("scale", placement.scale),
    )

    /** Adds all of an asset at [start], on the highest layer that is free there or on a new one. */
    fun addToLayer(asset: Long, start: Long): JSONObject =
        JSONObject().put("type", "addToLayer").put("asset", asset).put("start", start)

    fun addText(text: Text, start: Long): JSONObject =
        JSONObject().put("type", "addText").put("text", json(text)).put("start", start)

    fun setText(clip: Long, text: Text): JSONObject = onClip("setText", clip).put("text", json(text))

    /** Swaps a layer with the next one. Pictures and sound stay apart. */
    fun moveTrack(track: Long, up: Boolean): JSONObject = onTrack("moveTrack", track).put("up", up)

    /** Removes a layer with all its clips. */
    fun deleteTrack(track: Long): JSONObject = onTrack("deleteTrack", track)

    fun setVolume(track: Long, percent: Int): JSONObject = onTrack("setVolume", track).put("volume", percent)

    fun insertClip(track: Long, asset: Long, start: Long, length: Long, sourceIn: Long): JSONObject = JSONObject()
        .put("type", "insertClip")
        .put("track", track)
        .put("asset", asset)
        .put("start", start)
        .put("length", length)
        .put("sourceIn", sourceIn)

    /** Moves or trims a clip: what a finger has done that held its [grip] and let go at [to]. */
    fun drop(clip: Long, grip: Grip, to: Long): JSONObject = when (grip) {
        Grip.CLIP -> onClip("moveClip", clip).put("start", to)
        Grip.START -> onClip("trimStart", clip).put("to", to)
        Grip.END -> onClip("trimEnd", clip).put("to", to)
    }

    fun split(clip: Long, at: Long): JSONObject = onClip("split", clip).put("at", at)

    /** Removes a clip. With [closeGap], later clips move up to take its place. */
    fun delete(clip: Long, closeGap: Boolean): JSONObject = onClip(if (closeGap) "rippleDelete" else "deleteClip", clip)

    private fun json(text: Text) = JSONObject()
        .put("text", text.text)
        .put("font", text.font.code)
        .put("size", text.size)
        .put("color", text.color)
        .put("align", text.align.code)

    private fun onTrack(type: String, track: Long) = JSONObject().put("type", type).put("track", track)

    private fun onClip(type: String, clip: Long) = JSONObject().put("type", type).put("clip", clip)

    private const val FIT = "fit"
    internal const val FILL = "fill"
}

/** A project that is open in Rust. Every function throws [SalepCoreException] if Rust refuses. */
class Project private constructor(private val handle: Long) : Closeable {
    fun serialize(): ByteArray = NativeCore.projectSerialize(handle)

    fun state(): ProjectState = ProjectState.parse(NativeCore.snapshot(handle))

    fun apply(command: JSONObject): ProjectState =
        ProjectState.parse(NativeCore.apply(handle, command.toString().encodeToByteArray()))

    /**
     * Adds media, and a clip of it where [insert] would put one, or on any layer with [NativeCore.LAYER].
     * Only a video has an [index]. Returns the asset's ID.
     */
    fun import(media: JSONObject, index: FrameIndex?, track: Long, frame: Long): Long =
        NativeCore.assetAdd(handle, media.toString().encodeToByteArray(), index?.times ?: NO_TIMES, track, frame)

    /**
     * Adds a clip of an asset. If [frame] is in a gap, it starts there and stops at the next clip.
     * Otherwise it goes at the end of [track].
     */
    fun insert(track: Long, asset: Long, frame: Long): ProjectState {
        val (start, length, sourceIn) = LongArray(NativeCore.SPAN_VALUES)
            .also { NativeCore.place(handle, track, asset, frame, it) }
        return apply(Command.insertClip(track, asset, start, length, sourceIn))
    }

    fun attachIndex(asset: Long, index: FrameIndex) = NativeCore.assetAttachIndex(handle, asset, index.times)

    /**
     * Fills [out] and returns one of the `VIDEO_` values of [NativeCore]. A layer that an edit has just
     * removed is empty: playback asks about it until it gets the new state.
     */
    fun resolveVideo(track: Long, frame: Long, out: LongArray): Int = try {
        NativeCore.resolveVideo(handle, track, frame, out)
    } catch (error: SalepCoreException) {
        if (error.code != REMOVED) throw error
        NativeCore.VIDEO_GAP
    }

    /**
     * Fills [out] with the sound between two frames, and returns the number of segments. A layer that
     * an edit has just removed is silent.
     */
    fun resolveAudio(track: Long, start: Long, end: Long, out: LongArray): Int = try {
        NativeCore.resolveAudio(handle, track, start, end, out)
    } catch (error: SalepCoreException) {
        if (error.code != REMOVED) throw error
        0
    }

    fun lowestVisible(frame: Long): Long = NativeCore.lowestVisible(handle, frame)

    fun sampleAt(frame: Long): Long = NativeCore.sampleAt(handle, frame)

    fun frameAtSample(sample: Long): Long = NativeCore.frameAtSample(handle, sample)

    /** Where the playhead lands when it is dragged to [frame]: at a cut, if one is within [threshold]. */
    fun snap(frame: Long, threshold: Long): Long =
        NativeCore.snap(handle, frame, 0, NativeCore.NONE, threshold, NativeCore.NONE)

    /** Where [clip] would be if the finger that holds its [grip] let go at [frame]. */
    fun drag(clip: Clip, grip: Grip, frame: Long, playhead: Long, threshold: Long): Landing {
        val span = LongArray(NativeCore.SPAN_VALUES)
        val to = NativeCore.drag(handle, clip.id, grip.code, frame, playhead, threshold, span)
        return Landing(to, clip.copy(start = span[0], length = span[1], sourceIn = span[2]))
    }

    /**
     * Where the picture of [clip] goes when fingers move it by [dx] and [dy] and make it [zoom] millionths
     * as large. Distances are in 1/256 canvas pixels.
     */
    fun movePicture(clip: Clip, dx: Long, dy: Long, zoom: Long, threshold: Long): PictureMove {
        val out = LongArray(NativeCore.PICTURE_VALUES)
        NativeCore.movePicture(handle, clip.id, dx, dy, zoom, threshold, out)
        val placement = Placement(clip.fills, out[0].toInt(), out[1].toInt(), out[2].toInt())
        return PictureMove(clip.id, placement, out.copyOfRange(3, out.size))
    }

    /**
     * The thumbnails of [clip] from frame [from] up to but not including [to], each for at least
     * [atLeast] frames. The clip can be one from a [Landing].
     */
    fun filmstrip(clip: Clip, from: Long, to: Long, atLeast: Long): List<Thumbnail> {
        var values = LongArray(32 * NativeCore.THUMBNAIL_VALUES)
        while (true) {
            val count = NativeCore.filmstrip(
                handle, clip.asset, clip.start, clip.length, clip.sourceIn, from, to, atLeast, values,
            )
            val size = count * NativeCore.THUMBNAIL_VALUES
            if (size > values.size) {
                values = LongArray(size)
                continue
            }
            return (0 until size step NativeCore.THUMBNAIL_VALUES).map {
                Thumbnail(clip.asset, values[it], values[it + 1], values[it + 2], values[it + 3])
            }
        }
    }

    /** The distance between ruler marks: a round number of frames that is at least [atLeast]. */
    fun rulerStep(atLeast: Long): Long = NativeCore.rulerStep(handle, atLeast)

    fun undo(): ProjectState = ProjectState.parse(NativeCore.undo(handle))

    fun redo(): ProjectState = ProjectState.parse(NativeCore.redo(handle))

    fun timecode(frame: Long): String = NativeCore.timecode(handle, frame)

    override fun close() = NativeCore.projectClose(handle)

    companion object {
        private val NO_TIMES = LongArray(0)

        /** What Rust says about a layer that is not there. */
        private const val REMOVED = "unknownTrack"

        fun create(name: String, timebase: Timebase, canvas: Canvas): Project =
            Project(NativeCore.projectCreate(name, timebase.num, timebase.den, canvas.width, canvas.height))

        fun open(json: ByteArray): Project = Project(NativeCore.projectOpen(json))
    }
}
