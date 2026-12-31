// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.core

import java.io.Closeable
import org.json.JSONObject

/** The size of the finished picture, in pixels. */
data class Canvas(val width: Int, val height: Int)

/** What the screen shows about a project. Rust works out all of it. */
data class ProjectState(
    val name: String,
    val canvas: Canvas,
    val timebase: Timebase,
    val length: Long,
    val revision: Long,
    val canUndo: Boolean,
    val canRedo: Boolean,
) {
    internal companion object {
        fun parse(json: ByteArray): ProjectState {
            val state = JSONObject(json.decodeToString())
            val project = state.getJSONObject("project")
            val canvas = project.getJSONObject("canvas")
            val rate = project.getJSONObject("timebase").let { it.getInt("num") to it.getInt("den") }
            return ProjectState(
                name = project.getString("name"),
                canvas = Canvas(canvas.getInt("width"), canvas.getInt("height")),
                timebase = Timebase.entries.first { it.num to it.den == rate },
                length = state.getLong("length"),
                revision = state.getLong("revision"),
                canUndo = state.getBoolean("canUndo"),
                canRedo = state.getBoolean("canRedo"),
            )
        }
    }
}

/** The edits a screen can ask for. */
object Command {
    fun setCanvas(canvas: Canvas): JSONObject =
        JSONObject().put("type", "setCanvas").put("width", canvas.width).put("height", canvas.height)

    fun rename(name: String): JSONObject = JSONObject().put("type", "rename").put("name", name)
}

/** A project that is open in Rust. Every function throws [SalepCoreException] if Rust refuses. */
class Project private constructor(private val handle: Long) : Closeable {
    fun serialize(): ByteArray = NativeCore.projectSerialize(handle)

    fun state(): ProjectState = ProjectState.parse(NativeCore.snapshot(handle))

    fun apply(command: JSONObject): ProjectState =
        ProjectState.parse(NativeCore.apply(handle, command.toString().encodeToByteArray()))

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
