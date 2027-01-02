// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.content.Context
import android.opengl.EGLSurface
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import io.github.gnsic.salep.core.PictureMove
import io.github.gnsic.salep.core.ProjectState
import io.github.gnsic.salep.core.SalepCoreException
import io.github.gnsic.salep.core.SavedProject
import java.io.Closeable

/**
 * Shows frames of a project on a [Surface], with all the work on its own thread.
 *
 * If frames are asked for faster than they can be decoded, only the newest one is drawn.
 * [onShown] is called on that thread with what each drawn frame turned out to be. During playback it
 * is only called when that changes.
 */
class Preview(private val context: Context, private val onShown: (Shown) -> Unit) : Closeable {
    private class Request(val project: SavedProject, val state: ProjectState, val frame: Long, val move: PictureMove? = null)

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

    /** What to follow during playback. Then the frame of [request] does not matter. */
    @Volatile
    private var clock: PlaybackClock? = null
    private val followClock = Runnable(::follow)

    /** Whether the last frame had more videos than this phone can decode together. Then it was slow. */
    @Volatile
    var isSlow = false
        private set

    /** What was drawn last during playback. Used only on [thread]. */
    private var drawn: ProjectState? = null
    private var drawnFrame = NO_FRAME
    private var drawnShown: Shown? = null
    private var drawnSlow = false

    /** Guards [window], so a surface is never used after Android was told it is free. */
    private val lock = Any()
    private var window: Window? = null

    /** Shows [frame], and stops following the clock. With [move], a clip is where fingers have moved it. */
    fun show(project: SavedProject, state: ProjectState, frame: Long, move: PictureMove? = null) {
        clock = null
        request = Request(project, state, frame, move)
        handler.removeCallbacks(drawRequest)
        handler.post(drawRequest)
    }

    /**
     * Shows the frame that [clock] is at, until the next [show]. Frames that come too late are left
     * out. Call this again with the same clock after an edit.
     */
    fun follow(project: SavedProject, state: ProjectState, clock: PlaybackClock) {
        request = Request(project, state, NO_FRAME)
        this.clock = clock
        handler.removeCallbacks(followClock)
        handler.post(followClock)
    }

    /** Draws on [surface] from now on. Call this again when its size changes. */
    fun attach(surface: Surface, width: Int, height: Int) {
        replaceWindow(Window(surface, width, height))
        // This is the task that [show] cancels, so a frame is never drawn twice.
        handler.post(drawRequest)
    }

    /**
     * When this returns, the surface is no longer used. The phone has few decoders, so other
     * apps can have these until there is a surface again.
     */
    fun detach() {
        replaceWindow(null)
        freeDecoders()
    }

    /** What is on screen stays there. The next frame opens the decoders again. */
    fun freeDecoders() {
        handler.post { if (renderer.isInitialized()) renderer.value.closeDecoders() }
    }

    override fun close() {
        replaceWindow(null)
        clock = null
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
        drawnFrame = NO_FRAME
        val wanted = request ?: return
        // While a clock is followed, [follow] draws.
        if (wanted.frame != NO_FRAME) draw(wanted, wanted.frame)?.let(onShown)
    }

    /** Runs once for every frame that is shown, so nothing in here may make an object. */
    private fun follow() {
        val clock = clock ?: return
        val wanted = request ?: return
        try {
            val frame = clock.frame()
            val isNew = frame != drawnFrame || wanted.state !== drawn
            if (isNew) {
                val shown = draw(wanted, frame) ?: return
                // Otherwise pausing in the meantime could be answered with something older.
                if (shown != drawnShown || isSlow != drawnSlow || drawnFrame == NO_FRAME) onShown(shown)
                drawn = wanted.state
                drawnFrame = frame
                drawnShown = shown
                drawnSlow = isSlow
            }
            // Until just after the next frame has started. After the last one there is no hurry.
            val wait = (clock.millisUntil(frame + 1) + 1).coerceIn(if (isNew) 1 else SAME_FRAME_WAIT_MS, LONGEST_WAIT_MS)
            // If playback was started again in the meantime, this must not run twice.
            handler.removeCallbacks(followClock)
            handler.postDelayed(followClock, wait)
        } catch (_: SalepCoreException) {
            // The project was closed in the meantime.
        }
    }

    /** Returns null if the project was closed in the meantime. */
    private fun draw(wanted: Request, frame: Long): Shown? {
        egl.value.use(null)
        val shown = try {
            renderer.value.draw(wanted.project, wanted.state, frame, wanted.move)
        } catch (_: SalepCoreException) {
            return null
        }
        isSlow = renderer.value.isSlow
        synchronized(lock) {
            window?.let { window ->
                val target = window.egl ?: egl.value.window(window.surface).also { window.egl = it } ?: return@let
                egl.value.use(target)
                renderer.value.canvas.copyToWindow(window.width, window.height)
                egl.value.show(target)
                egl.value.use(null)
            }
        }
        return shown
    }

    private companion object {
        const val NO_FRAME = -1L
        const val SAME_FRAME_WAIT_MS = 5L
        const val LONGEST_WAIT_MS = 50L
    }
}
