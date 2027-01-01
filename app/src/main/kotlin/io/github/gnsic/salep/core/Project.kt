// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.core

import java.io.Closeable
import org.json.JSONArray
import org.json.JSONObject

/** The size of the finished picture, in pixels. */
data class Canvas(val width: Int, val height: Int)

/** Imported media. Without its index, [hasIndex] is false and nothing can be shown from it. */
data class Asset(val id: Long, val uri: String, val name: String, val hasIndex: Boolean)

/** Part of an asset on the timeline, from frame [start] up to but not including [end]. */
data class Clip(val id: Long, val asset: Long, val start: Long, val end: Long, val fills: Boolean)

/** What the screen shows about a project. Rust works out all of it. */
data class ProjectState(
    val name: String,
    val canvas: Canvas,
    val timebase: Timebase,
    val length: Long,
    val revision: Long,
    val canUndo: Boolean,
    val canRedo: Boolean,
    val assets: List<Asset>,
    /** The ID of the video track, and its clips from first to last. */
    val track: Long,
    val clips: List<Clip>,
) {
    fun clipAt(frame: Long): Clip? = clips.firstOrNull { frame in it.start until it.end }

    internal companion object {
        fun parse(json: ByteArray): ProjectState {
            val state = JSONObject(json.decodeToString())
            val project = state.getJSONObject("project")
            val canvas = project.getJSONObject("canvas")
            val rate = project.getJSONObject("timebase").let { it.getInt("num") to it.getInt("den") }
            val indexed = state.getJSONArray("media").objects()
                .associate { it.getLong("asset") to it.getBoolean("hasIndex") }
            val track = project.getJSONArray("tracks").getJSONObject(0)
            return ProjectState(
                name = project.getString("name"),
                canvas = Canvas(canvas.getInt("width"), canvas.getInt("height")),
                timebase = Timebase.entries.first { it.num to it.den == rate },
                length = state.getLong("length"),
                revision = state.getLong("revision"),
                canUndo = state.getBoolean("canUndo"),
                canRedo = state.getBoolean("canRedo"),
                assets = project.getJSONArray("assets").objects().map {
                    val id = it.getLong("id")
                    Asset(id, it.getString("uri"), it.getString("name"), indexed.getValue(id))
                },
                track = track.getLong("id"),
                clips = track.getJSONArray("clips").objects().map(::clip),
            )
        }

        private fun clip(json: JSONObject) = Clip(
            id = json.getLong("id"),
            asset = json.getLong("asset"),
            start = json.getLong("start"),
            end = json.getLong("start") + json.getLong("length"),
            fills = json.getJSONObject("placement").getString("mode") == Command.FILL,
        )

        private fun JSONArray.objects(): List<JSONObject> = (0 until length()).map(::getJSONObject)
    }
}

/** The edits a screen can ask for. */
object Command {
    fun setCanvas(canvas: Canvas): JSONObject =
        JSONObject().put("type", "setCanvas").put("width", canvas.width).put("height", canvas.height)

    fun rename(name: String): JSONObject = JSONObject().put("type", "rename").put("name", name)

    /** Shows the whole picture in the middle of the canvas, or covers the canvas with it. */
    fun setPlacement(clip: Long, fills: Boolean): JSONObject = JSONObject()
        .put("type", "setPlacement")
        .put("clip", clip)
        .put(
            "placement",
            JSONObject().put("mode", if (fills) FILL else FIT).put("offsetX", 0).put("offsetY", 0).put("scale", 1_000_000),
        )

    private const val FIT = "fit"
    internal const val FILL = "fill"
}

/** A project that is open in Rust. Every function throws [SalepCoreException] if Rust refuses. */
class Project private constructor(private val handle: Long) : Closeable {
    fun serialize(): ByteArray = NativeCore.projectSerialize(handle)

    fun state(): ProjectState = ProjectState.parse(NativeCore.snapshot(handle))

    fun apply(command: JSONObject): ProjectState =
        ProjectState.parse(NativeCore.apply(handle, command.toString().encodeToByteArray()))

    /** Adds media, and a clip of all of it at the end of [track]. Returns the asset's ID. */
    fun import(media: JSONObject, index: FrameIndex, track: Long): Long =
        NativeCore.assetAdd(handle, media.toString().encodeToByteArray(), index.times, track)

    fun attachIndex(asset: Long, index: FrameIndex) = NativeCore.assetAttachIndex(handle, asset, index.times)

    /** Fills [out] and returns one of the `VIDEO_` values of [NativeCore]. */
    fun resolveVideo(track: Long, frame: Long, out: LongArray): Int =
        NativeCore.resolveVideo(handle, track, frame, out)

    fun undo(): ProjectState = ProjectState.parse(NativeCore.undo(handle))

    fun redo(): ProjectState = ProjectState.parse(NativeCore.redo(handle))

    fun timecode(frame: Long): String = NativeCore.timecode(handle, frame)

    override fun close() = NativeCore.projectClose(handle)

    companion object {
        fun create(name: String, timebase: Timebase, canvas: Canvas): Project =
            Project(NativeCore.projectCreate(name, timebase.num, timebase.den, canvas.width, canvas.height))

        fun open(json: ByteArray): Project = Project(NativeCore.projectOpen(json))
    }
}
