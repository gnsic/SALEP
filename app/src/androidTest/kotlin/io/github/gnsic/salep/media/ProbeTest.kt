// Temporary: does a picture change while it is held?
package io.github.gnsic.salep.media

import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import io.github.gnsic.salep.core.*
import java.nio.ByteBuffer
import org.junit.Test

class ProbeTest {
    private val px = ByteBuffer.allocateDirect(320 * 180 * 4)

    private fun number(r: CanvasRenderer, d: VideoDecoder) = number(r, d.texture, d.matrix)

    private fun number(r: CanvasRenderer, texture: Int, matrix: FloatArray): Int {
        r.begin(Canvas(320, 180))
        r.draw(texture, matrix, 0, 0, 320 * 256, 180 * 256, 0)
        GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, r.framebuffer)
        GLES30.glReadPixels(0, 0, 320, 180, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, px)
        fun white(c: Int, row: Int) = (px.get(((179 - (row * 36 + 18)) * 320 + c * 40 + 20) * 4 + 1).toInt() and 0xFF) > 120
        val n = (0..7).sumOf { if (white(it, 1)) 128 shr it else 0 }
        val inverse = (0..7).sumOf { if (white(it, 3)) 0 else 128 shr it }
        return if (n == inverse) n else -1000 - n
    }

    @Test
    fun pattern() {
        val events = HandlerThread("e").apply { start() }
        val egl = Egl(); val r = CanvasRenderer()
        var told = 0
        for (round in 1..2) for ((clip, fps) in listOf("bframes" to 60, "vfr" to 60, "vfr" to 30, "bframes" to 30)) {
            val uri = Fixtures.uri(clip)
            val info = VideoFile.open(Fixtures.context, uri).use { it.read() }
            val times = info.index.times.sorted()
            val project = (0..(times.last() * fps / 1_000_000).toInt()).map { f -> times.indexOfLast { it <= (f * 1_000_000L + 430_000) / fps } }
            val order = project + project.reversed().filterIndexed { i, _ -> i % 3 == 0 } + project.shuffled(kotlin.random.Random(7)).take(60)
            var wrong = 0; var wrongRepeats = 0
            VideoDecoder(Fixtures.context, uri, info.index, Handler(events.looper)).use { d ->
                for ((at, i) in order.withIndex()) {
                    d.decode(times[i])
                    val n = number(r, d)
                    if (n == i) continue
                    wrong++
                    val repeat = at > 0 && order[at - 1] == i
                    if (repeat) wrongRepeats++
                    val again = number(r, d); Thread.sleep(50); val later = number(r, d)
                    if (told++ < 6) {
                        Log.i("SalepTest", "WRONG $clip@$fps step $at of ${order.size} (in order: ${at < project.size}) wanted $i (${times[i]}) saw $n, again $again, later $later, repeat $repeat, steps ${order.subList(maxOf(0, at - 5), at + 1)}")
                        VideoDecoder.trace.toList().takeLast(60).chunked(12).forEach { Log.i("SalepTest", "   $it") }
                    }
                }
            }
            Log.i("SalepTest", "$clip@$fps round $round: $wrong wrong of ${order.size}, $wrongRepeats of them repeats")
        }
        r.close(); egl.close(); events.quit()
    }

    /** No video at all: Android's own software canvas makes the pictures. */
    @Test
    fun plainCanvas() {
        val events = HandlerThread("e").apply { start() }
        val egl = Egl(); val r = CanvasRenderer()
        val name = IntArray(1); GLES30.glGenTextures(1, name, 0)
        val st = android.graphics.SurfaceTexture(name[0]); st.setDefaultBufferSize(320, 180)
        val arrived = java.util.concurrent.Semaphore(0)
        st.setOnFrameAvailableListener({ arrived.release() }, Handler(events.looper))
        val surface = android.view.Surface(st)
        val paint = android.graphics.Paint(); val matrix = FloatArray(16)
        var wrong = 0; val notes = ArrayList<String>(); val total = 3000
        for (i in 0 until total) {
            val n = i % 250
            val c = surface.lockCanvas(null)
            c.drawColor(android.graphics.Color.GRAY)
            for (col in 0..7) for (row in listOf(1, 3)) {
                val on = ((n shr (7 - col)) and 1 == 1) == (row == 1)
                paint.color = if (on) android.graphics.Color.WHITE else android.graphics.Color.BLACK
                c.drawRect(col * 40f, row * 36f, col * 40f + 40, row * 36f + 36, paint)
            }
            surface.unlockCanvasAndPost(c)
            arrived.acquire(); st.updateTexImage(); st.getTransformMatrix(matrix)
            val seen = number(r, name[0], matrix)
            if (seen == n) continue
            wrong++
            GLES30.glFinish(); val afterFinish = number(r, name[0], matrix)
            val started = System.nanoTime(); var later = afterFinish
            while (later != n && System.nanoTime() - started < 500_000_000) { Thread.sleep(1); later = number(r, name[0], matrix) }
            notes += "$n saw $seen, after glFinish $afterFinish, then $later in ${(System.nanoTime() - started) / 1_000_000} ms"
        }
        Log.i("SalepTest", "plain canvas: $wrong wrong of $total ${notes.take(8)}")
        surface.release(); st.release(); r.close(); egl.close(); events.quit()
    }
}
