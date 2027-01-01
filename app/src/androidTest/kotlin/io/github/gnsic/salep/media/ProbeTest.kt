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

    private fun number(r: CanvasRenderer, d: VideoDecoder): Int {
        r.begin(Canvas(320, 180))
        r.draw(d.texture, d.matrix, 0, 0, 320 * 256, 180 * 256, 0)
        GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, r.framebuffer)
        GLES30.glReadPixels(0, 0, 320, 180, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, px)
        fun white(c: Int, row: Int) = (px.get(((179 - (row * 36 + 18)) * 320 + c * 40 + 20) * 4 + 1).toInt() and 0xFF) > 120
        val n = (0..7).sumOf { if (white(it, 1)) 128 shr it else 0 }
        val inverse = (0..7).sumOf { if (white(it, 3)) 0 else 128 shr it }
        return if (n == inverse) n else -1000 - n
    }

    @Test
    fun hold() {
        val events = HandlerThread("e").apply { start() }
        val egl = Egl(); val r = CanvasRenderer()
        for (drop in listOf(true, false)) for (clip in listOf("bframes", "cfr", "opengop", "opengop-hevc")) {
            VideoDecoder.keepFrames = drop
            val uri = Fixtures.uri(clip)
            val info = VideoFile.open(Fixtures.context, uri).use { it.read() }
            val times = info.index.times.sorted()
            VideoDecoder(Fixtures.context, uri, info.index, Handler(events.looper)).use { d ->
                var firstWrong = 0; var changed = 0; val notes = ArrayList<String>()
                for ((i, t) in times.withIndex()) {
                    d.decode(t)
                    val first = number(r, d)
                    if (first != i) { firstWrong++; notes += "$i first $first" }
                    val started = System.nanoTime(); val seen = ArrayList<String>(); var last = first
                    repeat(8) {
                        Thread.sleep(4)
                        val n = number(r, d)
                        if (n != last) { seen += "$n@${(System.nanoTime() - started) / 1_000_000}ms"; last = n }
                    }
                    if (seen.isNotEmpty()) { changed++; notes += "$i became $seen" }
                }
                Log.i("SalepTest", "$clip keepFrames=$drop: first wrong $firstWrong, changed while held $changed of ${times.size} ${notes.take(14)}")
            }
        }
        r.close(); egl.close(); events.quit()
    }
}
