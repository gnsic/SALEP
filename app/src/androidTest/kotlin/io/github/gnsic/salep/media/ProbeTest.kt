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

    /** Jumps back and forth near the end of each clip, with and without waiting for the next frame. */
    @Test
    fun ends() {
        val events = HandlerThread("e").apply { start() }
        val egl = Egl(); val r = CanvasRenderer()
        for (clip in listOf("bframes", "vfr", "opengop", "opengop-hevc", "cfr")) for (wait in listOf(false, true)) {
            VideoDecoder.waitForNext = wait
            val uri = Fixtures.uri(clip)
            val info = VideoFile.open(Fixtures.context, uri).use { it.read() }
            val times = info.index.times.sorted()
            var total = 0; var failed = 0; val late = sortedMapOf<Int, Int>(); val notes = ArrayList<String>()
            val end = System.nanoTime() + 14_000_000_000
            VideoDecoder(Fixtures.context, uri, info.index, Handler(events.looper)).use { d ->
                while (System.nanoTime() < end) for (fromEnd in 0..11) {
                    val i = times.size - 1 - fromEnd
                    d.decode(times[i]); total++
                    val n = number(r, d)
                    if (n == i) continue
                    val started = System.nanoTime(); var later = n
                    while (later != i && System.nanoTime() - started < 500_000_000) { Thread.sleep(1); later = number(r, d) }
                    if (later != i) failed++
                    late.merge(fromEnd, 1, Int::plus)
                    notes += "$i saw $n, right after ${(System.nanoTime() - started) / 1_000_000} ms"
                }
            }
            Log.i("SalepTest", "$clip ${if (wait) "NEW" else "OLD"}: ${late.values.sum()} wrong of $total, by frames from the end $late, never right $failed ${notes.take(4)}")
        }
        VideoDecoder.waitForNext = true
        r.close(); egl.close(); events.quit()
    }
}
