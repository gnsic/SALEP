// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.view.Surface
import java.io.Closeable

/**
 * An OpenGL ES 3.0 context. It belongs to the thread that creates it. Only if it is
 * [forEncoder], its windows can be those of a video encoder.
 */
class Egl(forEncoder: Boolean = false) : Closeable {
    private val display: EGLDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private val config: EGLConfig
    private val context: EGLContext

    /** Drawing needs a surface even when nothing is on screen. */
    private val idle: EGLSurface

    init {
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1), "eglInitialize")
        val wanted = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            if (forEncoder) EGLExt.EGL_RECORDABLE_ANDROID else EGL14.EGL_NONE, EGL14.EGL_TRUE,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val found = EGL14.eglChooseConfig(display, wanted, 0, configs, 0, 1, IntArray(1), 0)
        config = configs[0].takeIf { found } ?: fail("eglChooseConfig")
        val es3 = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, es3, 0)
        check(context != EGL14.EGL_NO_CONTEXT, "eglCreateContext")
        val tiny = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
        idle = EGL14.eglCreatePbufferSurface(display, config, tiny, 0)
        use(null)
    }

    /** Returns null if the screen has already taken [surface] away. */
    fun window(surface: Surface): EGLSurface? =
        try {
            EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
                .takeIf { it != EGL14.EGL_NO_SURFACE }
        } catch (_: IllegalArgumentException) {
            null
        }

    /** Makes the default framebuffer that of [window], or of nothing visible. */
    fun use(window: EGLSurface?): Boolean {
        val surface = window ?: idle
        return EGL14.eglMakeCurrent(display, surface, surface, context)
    }

    /** Shows what was drawn. It returns false if the window is already gone. */
    fun show(window: EGLSurface): Boolean = EGL14.eglSwapBuffers(display, window)

    /** Says when the picture that [show] is about to hand to an encoder belongs. */
    fun setTime(window: EGLSurface, timeUs: Long) {
        check(EGLExt.eglPresentationTimeANDROID(display, window, timeUs * 1_000), "eglPresentationTimeANDROID")
    }

    fun destroy(window: EGLSurface) = EGL14.eglDestroySurface(display, window)

    override fun close() {
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(display, idle)
        EGL14.eglDestroyContext(display, context)
        EGL14.eglReleaseThread()
    }

    private fun check(ok: Boolean, call: String) {
        if (!ok) fail(call)
    }

    private fun fail(call: String): Nothing =
        throw IllegalStateException("$call failed: 0x${Integer.toHexString(EGL14.eglGetError())}")
}
