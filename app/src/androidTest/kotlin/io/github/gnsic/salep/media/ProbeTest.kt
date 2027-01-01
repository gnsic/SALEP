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
        val end = System.nanoTime() + 150_000_000_000
        var checked = 0; var allWrong = 0
        for (round in 1..9) for ((clip, fps) in listOf("bframes" to 60, "vfr" to 60, "vfr" to 30, "bframes" to 30)) {
            val uri = Fixtures.uri(clip)
            val info = VideoFile.open(Fixtures.context, uri).use { it.read() }
            val times = info.index.times.sorted()
            val project = (0..(times.last() * fps / 1_000_000).toInt()).map { f -> times.indexOfLast { it <= (f * 1_000_000L + 430_000) / fps } }
            val order = project + project.reversed().filterIndexed { i, _ -> i % 3 == 0 } + project.shuffled(kotlin.random.Random(7)).take(60)
            var wrong = 0; var wrongRepeats = 0
            VideoDecoder(Fixtures.context, uri, info.index, Handler(events.looper)).use { d ->
                for ((at, i) in order.withIndex()) {
                    if (System.nanoTime() > end) break
                    checked++
                    d.decode(times[i])
                    val n = number(r, d)
                    if (n == i) continue
                    wrong++; allWrong++
                    val repeat = at > 0 && order[at - 1] == i
                    if (repeat) wrongRepeats++
                    val started = System.nanoTime(); val again = number(r, d); var later = again
                    while (later != i && System.nanoTime() - started < 500_000_000) { Thread.sleep(1); later = number(r, d) }
                    Log.i("SalepTest", "LATE $clip@$fps wanted $i saw $n again $again then $later after ${(System.nanoTime() - started) / 1_000_000} ms")
                    if (told++ < 2) {
                        Log.i("SalepTest", "WRONG $clip@$fps step $at of ${order.size} (in order: ${at < project.size}) wanted $i (${times[i]}) saw $n, again $again, later $later, repeat $repeat, steps ${order.subList(maxOf(0, at - 5), at + 1)}")
                        VideoDecoder.trace.toList().takeLast(60).chunked(12).forEach { Log.i("SalepTest", "   $it") }
                    }
                }
            }
            if (wrong > 0) Log.i("SalepTest", "$clip@$fps round $round: $wrong wrong, $wrongRepeats of them repeats")
        }
        Log.i("SalepTest", "video: $allWrong wrong of $checked")
        r.close(); egl.close(); events.quit()
    }

    /** No video at all: this process writes numbered pictures, on the reading thread or on another one. */
    @Test
    fun handOver() {
        for (other in listOf(true, false)) for (yuv in listOf(true, false)) handOver(other, yuv)
    }

    private fun handOver(otherThread: Boolean, yuv: Boolean) {
        val events = HandlerThread("e").apply { start() }
        val writer = java.util.concurrent.Executors.newSingleThreadExecutor()
        val egl = Egl(); val r = CanvasRenderer()
        val name = IntArray(1); GLES30.glGenTextures(1, name, 0)
        val st = android.graphics.SurfaceTexture(name[0]); st.setDefaultBufferSize(320, 180)
        val arrived = java.util.concurrent.Semaphore(0)
        st.setOnFrameAvailableListener({ arrived.release() }, Handler(events.looper))
        val surface = android.view.Surface(st)
        val images = if (yuv) android.media.ImageWriter.newInstance(surface, 3, android.graphics.ImageFormat.YUV_420_888) else null
        val paint = android.graphics.Paint(); val matrix = FloatArray(16)
        fun on(n: Int, col: Int, row: Int) = ((n shr (7 - col)) and 1 == 1) == (row == 1)
        fun write(n: Int, time: Long) {
            if (images == null) {
                val c = surface.lockCanvas(null)
                c.drawColor(android.graphics.Color.GRAY)
                for (col in 0..7) for (row in listOf(1, 3)) {
                    paint.color = if (on(n, col, row)) android.graphics.Color.WHITE else android.graphics.Color.BLACK
                    c.drawRect(col * 40f, row * 36f, col * 40f + 40, row * 36f + 36, paint)
                }
                surface.unlockCanvasAndPost(c)
                return
            }
            val image = images.dequeueInputImage()
            for ((p, plane) in image.planes.withIndex()) {
                val b = plane.buffer
                if (p > 0) { for (at in 0 until b.capacity()) b.put(at, 128.toByte()); continue }
                val line = ByteArray(320)
                for (y in 0 until 180) {
                    val row = y / 36
                    for (x in 0 until 320) line[x] = (if (row != 1 && row != 3) 128 else if (on(n, x / 40, row)) 235 else 16).toByte()
                    b.position(y * plane.rowStride); b.put(line)
                }
            }
            image.timestamp = time
            images.queueInputImage(image)
        }
        var wrong = 0; var wrongTime = 0; var total = 0; val notes = ArrayList<String>()
        val end = System.nanoTime() + 40_000_000_000
        while (System.nanoTime() < end) {
            val n = total++ % 250
            val time = total * 1_000_000L
            if (otherThread) writer.execute { write(n, time) } else write(n, time)
            if (!arrived.tryAcquire(20, java.util.concurrent.TimeUnit.SECONDS)) { notes += "$n never arrived"; break }
            st.updateTexImage(); st.getTransformMatrix(matrix)
            if (yuv && st.timestamp != time) wrongTime++
            val seen = number(r, name[0], matrix)
            if (seen == n) continue
            wrong++
            val started = System.nanoTime()
            GLES30.glFinish(); val afterFinish = number(r, name[0], matrix)
            var later = afterFinish
            while (later != n && System.nanoTime() - started < 500_000_000) { Thread.sleep(1); later = number(r, name[0], matrix) }
            notes += "$n saw $seen, after glFinish $afterFinish, then $later in ${(System.nanoTime() - started) / 1_000_000} ms"
        }
        Log.i("SalepTest", "hand-over, ${if (otherThread) "other" else "same"} thread, ${if (yuv) "YUV" else "RGB"}: $wrong wrong of $total, $wrongTime wrong times ${notes.take(8)}")
        writer.shutdown(); writer.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS)
        images?.close(); surface.release(); st.release(); r.close(); egl.close(); events.quit()
    }
}
