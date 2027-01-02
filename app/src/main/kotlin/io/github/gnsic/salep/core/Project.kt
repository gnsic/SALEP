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

/**
 * Where a picture goes. Offsets are in millionths of the canvas, [scale] in millionths, and [angle] is
 * clockwise in thousandths of a degree.
 */
data class Placement(val fills: Boolean, val offsetX: Int, val offsetY: Int, val scale: Int, val angle: Int = 0) {
    companion object {
        /** In the middle of the canvas, as large as fits, or so large that it covers all of it. */
        fun middle(fills: Boolean) = Placement(fills, 0, 0, 1_000_000)
    }
}

/** What fingers do to a picture: see [NativeCore.movePicture]. */
data class Gesture(val dx: Long, val dy: Long, val zoom: Long = 1_000_000, val turn: Long = 0)

/** A number of a placement that can be changed on its own. [code] is its name in Rust. */
enum class Part(internal val code: Int, val property: Property) {
    X(NativeCore.PART_X, Property.POSITION),
    Y(NativeCore.PART_Y, Property.POSITION),
    SCALE(NativeCore.PART_SCALE, Property.SCALE),
    ANGLE(NativeCore.PART_ANGLE, Property.ANGLE),
}

/** What can have keys. [number] and [code] are its names in Rust. */
enum class Property(internal val number: Int, internal val code: String) {
    POSITION(NativeCore.PROPERTY_POSITION, "position"),
    SCALE(NativeCore.PROPERTY_SCALE, "scale"),
    ANGLE(NativeCore.PROPERTY_ANGLE, "angle"),
}

/** How a value gets from one key to the next. */
sealed interface Curve {
    data object Linear : Curve

    data object Hold : Curve

    /** The two handles in thousandths: time and value of the first one, and of the second one. */
    data class Bezier(val x1: Int, val y1: Int, val x2: Int, val y2: Int) : Curve
}

/** What there is to show about the keys of a property at one frame. */
data class KeyInfo(
    val isAnimated: Boolean,
    val isKey: Boolean,
    /** The keys before and after it. */
    val previous: Long?,
    val next: Long?,
    /** How the value changes here, if it is on its way to another key. */
    val curve: Curve?,
)

/** Where the picture of a [clip] is at [frame], or goes from there. Rust works out all of it. */
class PictureMove(val clip: Long, val frame: Long, fills: Boolean, private val values: LongArray) {
    val placement = Placement(fills, values[0].toInt(), values[1].toInt(), values[2].toInt(), values[3].toInt())

    /** Left, top, width and height in 1/256 pixels, before it is turned around its middle. */
    val rect: LongArray = values.copyOfRange(4, 8)

    /** The turn, as sine and cosine. */
    val sin: Float get() = values[8].toFloat() / TURN_ONE
    val cos: Float get() = values[9].toFloat() / TURN_ONE

    /** Changes what [NativeCore.resolveVideo] has written to [shown], so that it is drawn here. */
    fun putInto(shown: LongArray) {
        // The letters get larger with their lines, and only an animated text has other sizes too.
        if (shown[5] > 0) {
            val isStill = shown[1] == shown[2]
            shown[1] = shown[1] * rect[2] / shown[5]
            if (isStill) shown[2] = shown[1]
        }
        values.copyInto(shown, 3, 4, 8)
        values.copyInto(shown, 8, 8, 11)
    }

    /** The lines it snapped to, in 1/256 pixels from the left and from the top of the canvas. */
    val guideX: Long? get() = values[11].takeIf { it != NativeCore.NONE }
    val guideY: Long? get() = values[12].takeIf { it != NativeCore.NONE }

    /** A number in hundredths of a pixel, a percent or a degree. */
    fun shown(part: Part): Long = values[13 + part.code]

    /** The size of the picture in hundredths of a pixel. */
    val width: Long get() = values[17]
    val height: Long get() = values[18]

    internal companion object {
        /** What sines and cosines count in. */
        const val TURN_ONE = 1L shl 30
    }
}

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
    /** The timeline frames with keys, without those that the clip hides. */
    val keys: List<Long> = emptyList(),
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
            val keys = state.getJSONArray("keys").objects().associate {
                val frames = it.getJSONArray("frames")
                it.getLong("clip") to (0 until frames.length()).map(frames::getLong)
            }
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
                        it.getJSONArray("clips").objects().map { clip -> clip(clip, keys) },
                    )
                },
            )
        }

        private fun kind(code: String) = TrackKind.entries.first { it.code == code }

        private fun clip(json: JSONObject, keys: Map<Long, List<Long>>) = Clip(
            id = json.getLong("id"),
            asset = json.optLong("asset"),
            start = json.getLong("start"),
            length = json.getLong("length"),
            sourceIn = json.getLong("sourceIn"),
            placement = json.getJSONObject("placement").let {
                Placement(it.getString("mode") == Command.FILL, it.getInt("offsetX"), it.getInt("offsetY"), it.getInt("scale"), it.optInt("angle"))
            },
            text = json.optJSONObject("text")?.let(::text),
            keys = keys[json.getLong("id")].orEmpty(),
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
            .put("scale", placement.scale)
            .put("angle", placement.angle),
    )

    /**
     * Saves where a picture was moved to. Values with keys get one at its frame, unless they are still
     * the same. The others change in the whole clip.
     */
    fun drop(move: PictureMove): JSONObject = atFrame("setValues", move.clip, move.frame).put(
        "values",
        JSONObject()
            .put("position", JSONArray(listOf(move.placement.offsetX, move.placement.offsetY)))
            .put("scale", move.placement.scale)
            .put("angle", move.placement.angle),
    )

    /** Keeps what is seen at [frame] there, so that it can change before and after it. */
    fun addKey(clip: Long, frame: Long, property: Property): JSONObject =
        atFrame("addKey", clip, frame).put("property", property.code)

    fun deleteKey(clip: Long, frame: Long, property: Property): JSONObject =
        atFrame("deleteKey", clip, frame).put("property", property.code)

    /** Removes all keys of a property. It stays as it is at [frame]. */
    fun clearKeys(clip: Long, frame: Long, property: Property): JSONObject =
        atFrame("clearKeys", clip, frame).put("property", property.code)

    /** Moves all keys at one frame. */
    fun moveKeys(clip: Long, from: Long, to: Long): JSONObject =
        onClip("moveKeys", clip).put("from", from).put("to", to)

    /** Changes how a property gets from the key at or before [frame] to the next one. */
    fun setCurve(clip: Long, frame: Long, property: Property, curve: Curve): JSONObject =
        atFrame("setCurve", clip, frame).put("property", property.code).put(
            "curve",
            when (curve) {
                Curve.Linear -> "linear"
                Curve.Hold -> "hold"
                is Curve.Bezier -> JSONArray(listOf(curve.x1, curve.y1, curve.x2, curve.y2))
            },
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

    private fun atFrame(type: String, clip: Long, frame: Long) = onClip(type, clip).put("frame", frame)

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
        // A clip takes its keys along. Trimming leaves them where they are.
        val moved = if (grip == Grip.CLIP) span[0] - clip.start else 0
        val keys = if (moved == 0L) clip.keys else clip.keys.map { it + moved }
        return Landing(to, clip.copy(start = span[0], length = span[1], sourceIn = span[2], keys = keys))
    }

    /** Where the picture of [clip] goes when fingers move it from where it is at [frame]. */
    fun movePicture(clip: Clip, frame: Long, gesture: Gesture, threshold: Long): PictureMove {
        val out = LongArray(NativeCore.PICTURE_VALUES)
        val (dx, dy, zoom, turn) = gesture
        NativeCore.movePicture(handle, clip.id, frame, dx, dy, zoom, turn, threshold, out)
        return PictureMove(clip.id, frame, clip.fills, out)
    }

    /**
     * Where the picture of [clip] goes when one number of its placement at [frame] becomes [value]
     * hundredths, or goes up by that with [isStep].
     */
    fun adjustPicture(clip: Clip, frame: Long, part: Part, value: Long, isStep: Boolean): PictureMove {
        val out = LongArray(NativeCore.PICTURE_VALUES)
        val how = if (isStep) NativeCore.ADJUST_BY else NativeCore.ADJUST_TO
        NativeCore.adjustPicture(handle, clip.id, frame, part.code, how, value, out)
        return PictureMove(clip.id, frame, clip.fills, out)
    }

    fun keyInfo(clip: Long, property: Property, frame: Long): KeyInfo {
        val out = LongArray(NativeCore.KEY_VALUES)
        NativeCore.keyInfo(handle, clip, property.number, frame, out)
        return KeyInfo(
            isAnimated = out[0] != 0L,
            isKey = out[1] != 0L,
            previous = out[2].takeIf { it != NativeCore.NONE },
            next = out[3].takeIf { it != NativeCore.NONE },
            curve = when (out[4].toInt()) {
                NativeCore.CURVE_LINEAR -> Curve.Linear
                NativeCore.CURVE_HOLD -> Curve.Hold
                NativeCore.CURVE_BEZIER -> Curve.Bezier(out[5].toInt(), out[6].toInt(), out[7].toInt(), out[8].toInt())
                else -> null
            },
        )
    }

    /** Where the keys at [from] would be if the finger that drags them let go at [to]. */
    fun dragKey(clip: Long, from: Long, to: Long, playhead: Long, threshold: Long): Long =
        NativeCore.dragKey(handle, clip, from, to, playhead, threshold)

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
