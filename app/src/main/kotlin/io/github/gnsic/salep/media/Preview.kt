// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.content.Context
import android.opengl.EGLSurface
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import io.github.gnsic.salep.core.ProjectState
import io.github.gnsic.salep.core.SalepCoreException
import io.github.gnsic.salep.core.SavedProject
import java.io.Closeable

/**
 * Shows frames of a project on a [Surface], with all the work on its own thread.
 *
 * If frames are asked for faster than they can be decoded, only the newest one is drawn.
 * [onShown] is called on that thread with what each drawn frame turned out to be.
 */
class Preview(private val context: Context, private val onShown: (Shown) -> Unit) : Closeable {
    private class Request(val project: SavedProject, val state: ProjectState, val frame: Long)

    private class Window(val surface: Surface, val width: Int, val height: Int) {
        var egl: EGLSurface? = null
    }

    private val thread = HandlerThread("preview").apply { start() }
    private val handler = Handler(thread.looper)

    /** Both exist only on [thread], from the first frame on. */
    private val egl = lazy { Egl() }
    private val renderer = lazy { FrameRenderer(context) }

    @Volatile
    private var request: Request? = null
    private val drawRequest = Runnable(::drawNow)

    /** Guards [window], so a surface is never used after Android was told it is free. */
    private val lock = Any()
    private var window: Window? = null

    fun show(project: SavedProject, state: ProjectState, frame: Long) {
        request = Request(project, state, frame)
        handler.removeCallbacks(drawRequest)
        handler.post(drawRequest)
    }

    /** Draws on [surface] from now on. Call this again when its size changes. */
    fun attach(surface: Surface, width: Int, height: Int) {
        replaceWindow(Window(surface, width, height))
        handler.post(drawRequest)
    }

    /**
     * When this returns, the surface is no longer used. The phone has few decoders, so other
     * apps can have this one until there is a surface again.
     */
    fun detach() {
        replaceWindow(null)
        handler.post { if (renderer.isInitialized()) renderer.value.closeDecoder() }
    }

    override fun close() {
        replaceWindow(null)
        request = null
        handler.post {
            if (renderer.isInitialized()) renderer.value.close()
            if (egl.isInitialized()) egl.value.close()
            thread.quit()
        }
    }

    private fun replaceWindow(new: Window?) {
        val old = synchronized(lock) { window.also { window = new } } ?: return
        handler.post { old.egl?.let(egl.value::destroy) }
    }

    private fun drawNow() {
        val wanted = request ?: return
        egl.value.use(null)
        val shown = try {
            renderer.value.draw(wanted.project, wanted.state, wanted.frame)
        } catch (_: SalepCoreException) {
            // The project was closed in the meantime.
            return
        }
        synchronized(lock) {
            window?.let { window ->
                val target = window.egl ?: egl.value.window(window.surface).also { window.egl = it } ?: return@let
                egl.value.use(target)
                renderer.value.canvas.copyToWindow(window.width, window.height)
                egl.value.show(target)
                egl.value.use(null)
            }
        }
        onShown(shown)
    }
}
