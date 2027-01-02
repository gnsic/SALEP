// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.opengl.GLES11Ext
import android.opengl.GLES30
import io.github.gnsic.salep.core.Canvas
import io.github.gnsic.salep.core.PictureMove
import java.io.Closeable

/**
 * Draws pictures onto a canvas-sized framebuffer, one over the other.
 *
 * This is the only code that draws them, so everything the app shows or exports looks the
 * same. Use it on one thread that has an [Egl] context.
 */
class CanvasRenderer : Closeable {
    /** Draws one texture of the kind that [fragment] reads. */
    private class Program(fragment: String) {
        val id = link(VERTEX, fragment)
        private val rect = GLES30.glGetUniformLocation(id, "rect")
        private val turn = GLES30.glGetUniformLocation(id, "turn")
        private val crop = GLES30.glGetUniformLocation(id, "crop")

        fun draw(x: Float, y: Float, width: Float, height: Float, turnBy: FloatArray, cropBy: FloatArray) {
            GLES30.glUseProgram(id)
            GLES30.glUniform4f(rect, x, y, width, height)
            GLES30.glUniformMatrix3fv(turn, 1, false, turnBy, 0)
            GLES30.glUniformMatrix4fv(crop, 1, false, cropBy, 0)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        }
    }

    /**
     * Draws one texture that is turned around a point, or lies between two pixels. Its outermost pixel
     * fades into what is there, and nothing else is different.
     */
    private class SoftProgram(declaration: String) {
        val id = link(SOFT_VERTEX, declaration + SOFT_FRAGMENT)
        private val canvasSize = GLES30.glGetUniformLocation(id, "canvas")
        private val pivot = GLES30.glGetUniformLocation(id, "pivot")
        private val box = GLES30.glGetUniformLocation(id, "box")
        private val spin = GLES30.glGetUniformLocation(id, "spin")
        private val turn = GLES30.glGetUniformLocation(id, "turn")
        private val crop = GLES30.glGetUniformLocation(id, "crop")

        fun draw(canvas: Canvas, at: Spot, turnBy: FloatArray, cropBy: FloatArray) {
            GLES30.glUseProgram(id)
            GLES30.glUniform2f(canvasSize, canvas.width.toFloat(), canvas.height.toFloat())
            GLES30.glUniform2f(pivot, at.pivotX, at.pivotY)
            GLES30.glUniform4f(box, at.left, at.top, at.width, at.height)
            GLES30.glUniform2f(spin, at.cos, at.sin)
            GLES30.glUniformMatrix3fv(turn, 1, false, turnBy, 0)
            GLES30.glUniformMatrix4fv(crop, 1, false, cropBy, 0)
            GLES30.glEnable(GLES30.GL_BLEND)
            // The shader has multiplied the colours by what the edge covers.
            GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            GLES30.glDisable(GLES30.GL_BLEND)
        }
    }

    /**
     * Where a soft picture goes, in canvas pixels. [left] and [top] count from the pivot, before the
     * clockwise turn around it. It is used again and again, so that drawing makes no object.
     */
    class Spot {
        var pivotX = 0f
            private set
        var pivotY = 0f
            private set
        var left = 0f
            private set
        var top = 0f
            private set
        var width = 0f
            private set
        var height = 0f
            private set
        var sin = 0f
            private set
        var cos = 1f
            private set

        /** The turn around the middle of a rectangle in 1/256 pixels. [sin] and [cos] are in 1/2^30. */
        fun around(x: Long, y: Long, width: Long, height: Long, sin: Long, cos: Long) {
            pivotX = (x + width / 2.0).toFloat() / UNITS
            pivotY = (y + height / 2.0).toFloat() / UNITS
            this.sin = sin.toFloat() / PictureMove.TURN_ONE
            this.cos = cos.toFloat() / PictureMove.TURN_ONE
            box(-width / 2.0, -height / 2.0, width.toDouble(), height.toDouble())
        }

        /** Another rectangle than that one, in 1/256 pixels from the pivot. */
        fun box(left: Double, top: Double, width: Double, height: Double) {
            this.left = left.toFloat() / UNITS
            this.top = top.toFloat() / UNITS
            this.width = width.toFloat() / UNITS
            this.height = height.toFloat() / UNITS
        }
    }

    private val video = Program(VIDEO_FRAGMENT)
    private val plain = lazy { Program(PLAIN_FRAGMENT) }
    private val softVideo = lazy { SoftProgram(EXTERNAL_PICTURE) }
    private val softPlain = lazy { SoftProgram(FLAT_PICTURE) }
    private val names = IntArray(1)
    private var texture = 0
    private var canvas = Canvas(0, 0)

    /** Holds the finished picture. */
    val framebuffer: Int = GLES30.glGenFramebuffers(1, names, 0).let { names[0] }

    /** Clears the picture to black, first changing its size if needed. */
    fun begin(canvas: Canvas) {
        // Also before resizing: some drivers refuse to delete a picture whose framebuffer is only
        // bound for reading, as copyToWindow leaves it.
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, framebuffer)
        if (canvas != this.canvas) resize(canvas)
        GLES30.glViewport(0, 0, canvas.width, canvas.height)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
    }

    /**
     * Draws the external texture [picture].
     *
     * [x], [y], [width] and [height] are where the upright picture goes, in 1/256 canvas pixels.
     * [rotation] is the clockwise turn that makes the stored picture upright. [matrix] comes
     * from the `SurfaceTexture` and holds the decoder's crop and vertical flip.
     */
    fun draw(picture: Int, matrix: FloatArray, x: Long, y: Long, width: Long, height: Long, rotation: Int) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, picture)
        val across = canvas.width * UNITS
        val down = canvas.height * UNITS
        video.draw(x / across, y / down, width / across, height / down, turnFor(rotation), matrix)
        check()
    }

    /**
     * Draws the texture [picture] of an upright image or text over what is there. Its top row comes
     * first, and its colours are already multiplied by their transparency.
     */
    fun drawStill(picture: Int, x: Long, y: Long, width: Long, height: Long) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, picture)
        val across = canvas.width * UNITS
        val down = canvas.height * UNITS
        GLES30.glEnable(GLES30.GL_BLEND)
        // With GL_SRC_ALPHA, the colours would be multiplied twice, and soft edges would be dark.
        GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        plain.value.draw(x / across, y / down, width / across, height / down, TURN_0, TOP_FIRST)
        GLES30.glDisable(GLES30.GL_BLEND)
        check()
    }

    /**
     * Draws the external texture [picture] with soft edges. This is the only time that video is blended.
     * [rotation] and [matrix] are as for [draw].
     */
    fun drawSoft(picture: Int, matrix: FloatArray, rotation: Int, at: Spot) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, picture)
        softVideo.value.draw(canvas, at, turnFor(rotation), matrix)
        check()
    }

    /** Draws the texture [picture] as [drawStill] does, but with soft edges. */
    fun drawStillSoft(picture: Int, at: Spot) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, picture)
        softPlain.value.draw(canvas, at, TURN_0, TOP_FIRST)
        check()
    }

    /** Copies the finished picture to the current window. */
    fun copyToWindow(width: Int, height: Int) {
        GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, framebuffer)
        GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, 0)
        GLES30.glBlitFramebuffer(
            0, 0, canvas.width, canvas.height, 0, 0, width, height,
            GLES30.GL_COLOR_BUFFER_BIT, GLES30.GL_LINEAR,
        )
        check()
    }

    /**
     * Copies the finished picture to the current window after a quarter turn anticlockwise. The
     * window has to be as wide as the canvas is high, and as high as the canvas is wide.
     */
    fun copyToWindowTurned() {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, canvas.height, canvas.width)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
        plain.value.draw(0f, 0f, 1f, 1f, TURN_270, WHOLE)
        check()
    }

    override fun close() {
        names[0] = framebuffer
        GLES30.glDeleteFramebuffers(1, names, 0)
        names[0] = texture
        GLES30.glDeleteTextures(1, names, 0)
        GLES30.glDeleteProgram(video.id)
        if (plain.isInitialized()) GLES30.glDeleteProgram(plain.value.id)
        for (soft in listOf(softVideo, softPlain)) if (soft.isInitialized()) GLES30.glDeleteProgram(soft.value.id)
    }

    private fun resize(canvas: Canvas) {
        names[0] = texture
        GLES30.glDeleteTextures(1, names, 0)
        GLES30.glGenTextures(1, names, 0)
        texture = names[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
        // The default looks for smaller copies of the picture, and without them some drivers draw black.
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, GLES30.GL_RGBA8, canvas.width, canvas.height)
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, texture, 0,
        )
        this.canvas = canvas
        check()
    }

    private fun check() {
        val error = GLES30.glGetError()
        if (error != GLES30.GL_NO_ERROR) throw IllegalStateException("OpenGL error 0x${Integer.toHexString(error)}")
    }

    private companion object {
        /** Rust measures in 1/256 pixels. */
        const val UNITS = 256f

        /**
         * `corner` runs from (0, 0) at the top left to (1, 1) at the bottom right of the upright
         * picture. `turn` finds the same point in the stored picture, also from its top left.
         * Only then does it become an OpenGL coordinate, which counts from the bottom.
         */
        const val VERTEX = """#version 300 es
            uniform vec4 rect;
            uniform mat3 turn;
            uniform mat4 crop;
            out vec2 at;
            void main() {
                vec2 corner = vec2(gl_VertexID & 1, gl_VertexID >> 1);
                vec2 place = rect.xy + corner * rect.zw;
                gl_Position = vec4(place.x * 2.0 - 1.0, 1.0 - place.y * 2.0, 0.0, 1.0);
                vec2 stored = (turn * vec3(corner, 1.0)).xy;
                at = (crop * vec4(stored.x, 1.0 - stored.y, 0.0, 1.0)).xy;
            }"""

        const val VIDEO_FRAGMENT = """#version 300 es
            #extension GL_OES_EGL_image_external_essl3 : require
            precision highp float;
            uniform samplerExternalOES picture;
            in vec2 at;
            out vec4 color;
            void main() { color = vec4(texture(picture, at).rgb, 1.0); }"""

        const val PLAIN_FRAGMENT = """#version 300 es
            precision highp float;
            uniform sampler2D picture;
            in vec2 at;
            out vec4 color;
            void main() { color = texture(picture, at); }"""

        /** One pixel larger than the picture on every side, because its edge ends half a pixel outside. */
        const val SOFT_VERTEX = """#version 300 es
            uniform highp vec2 canvas;
            uniform highp vec2 pivot;
            uniform highp vec4 box;
            uniform highp vec2 spin;
            void main() {
                vec2 corner = vec2(gl_VertexID & 1, gl_VertexID >> 1);
                vec2 spot = box.xy - 1.0 + corner * (box.zw + 2.0);
                vec2 place = pivot + vec2(spot.x * spin.x - spot.y * spin.y, spot.x * spin.y + spot.y * spin.x);
                gl_Position = vec4(place.x / canvas.x * 2.0 - 1.0, 1.0 - place.y / canvas.y * 2.0, 0.0, 1.0);
            }"""

        const val EXTERNAL_PICTURE = """#version 300 es
            #extension GL_OES_EGL_image_external_essl3 : require
            precision highp float;
            uniform samplerExternalOES picture;
            vec4 colorAt(vec2 at) { return vec4(texture(picture, at).rgb, 1.0); }"""

        const val FLAT_PICTURE = """#version 300 es
            precision highp float;
            uniform sampler2D picture;
            vec4 colorAt(vec2 at) { return texture(picture, at); }"""

        /**
         * Turns the middle of the pixel back to find out where it is in the picture, and how much of the
         * pixel the picture covers.
         *
         * `corner` stays inside the picture, before the turn and the crop. So the edge never shows what
         * is next to the picture in the decoder's memory.
         */
        const val SOFT_FRAGMENT = """
            uniform highp vec2 canvas;
            uniform highp vec2 pivot;
            uniform highp vec4 box;
            uniform highp vec2 spin;
            uniform mat3 turn;
            uniform mat4 crop;
            out vec4 color;
            void main() {
                vec2 place = vec2(gl_FragCoord.x, canvas.y - gl_FragCoord.y) - pivot;
                vec2 spot = vec2(place.x * spin.x + place.y * spin.y, place.y * spin.x - place.x * spin.y) - box.xy;
                vec2 covered = clamp(min(spot + 0.5, box.zw) - max(spot - 0.5, 0.0), 0.0, 1.0);
                vec2 corner = clamp(spot / box.zw, 0.0, 1.0);
                vec2 stored = (turn * vec3(corner, 1.0)).xy;
                vec2 at = (crop * vec4(stored.x, 1.0 - stored.y, 0.0, 1.0)).xy;
                color = colorAt(at) * (covered.x * covered.y);
            }"""

        /** No crop. */
        val WHOLE = floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)

        /** For a picture whose first row is the highest one. OpenGL expects the lowest. */
        val TOP_FIRST = floatArrayOf(1f, 0f, 0f, 0f, 0f, -1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 1f, 0f, 1f)

        // Each line is one column: what x adds, what y adds, and where (0, 0) goes.
        val TURN_0 = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        val TURN_90 = floatArrayOf(0f, -1f, 0f, 1f, 0f, 0f, 0f, 1f, 1f)
        val TURN_180 = floatArrayOf(-1f, 0f, 0f, 0f, -1f, 0f, 1f, 1f, 1f)
        val TURN_270 = floatArrayOf(0f, 1f, 0f, -1f, 0f, 0f, 1f, 0f, 1f)

        fun turnFor(rotation: Int): FloatArray = when (rotation) {
            0 -> TURN_0
            90 -> TURN_90
            180 -> TURN_180
            270 -> TURN_270
            else -> throw IllegalArgumentException("Rotation $rotation")
        }

        fun link(vertex: String, fragment: String): Int {
            val program = GLES30.glCreateProgram()
            for ((type, source) in listOf(GLES30.GL_VERTEX_SHADER to vertex, GLES30.GL_FRAGMENT_SHADER to fragment)) {
                val shader = GLES30.glCreateShader(type)
                GLES30.glShaderSource(shader, source)
                GLES30.glCompileShader(shader)
                GLES30.glAttachShader(program, shader)
                // It stays until the program goes.
                GLES30.glDeleteShader(shader)
            }
            GLES30.glLinkProgram(program)
            val linked = IntArray(1)
            GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, linked, 0)
            check(linked[0] == GLES30.GL_TRUE) { "Shader: ${GLES30.glGetProgramInfoLog(program)}" }
            return program
        }
    }
}
