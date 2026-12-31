// Temporary: shows what 10-bit pictures look like.
package io.github.gnsic.salep.media

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.opengl.GLES30
import android.util.Log
import io.github.gnsic.salep.core.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Test

class ProbeTest {
    private fun log(s: String) { Log.i("SalepTest", s) }

    @Test
    fun hdr() {
        val root = File(Fixtures.context.cacheDir, "probe").also { it.deleteRecursively() }
        val file = VideoFile.open(Fixtures.context, Fixtures.uri("hdr-av1"))
        log("format ${file.format}")
        val caps = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.first { it.name == file.decoder }
            .getCapabilitiesForType("video/av01")
        log("colors ${caps.colorFormats.map { Integer.toHexString(it) }} profiles ${caps.profileLevels.map { it.profile }.distinct()}")
        // What the decoder makes without a surface.
        val codec = MediaCodec.createByCodecName(file.decoder)
        codec.configure(file.format, null, null, 0); codec.start()
        val info = MediaCodec.BufferInfo(); var done = false; var fed = 0
        while (!done) {
            val i = if (fed < 10) codec.dequeueInputBuffer(1000) else -1
            if (i >= 0) { val n = file.extractor.readSampleData(codec.getInputBuffer(i)!!, 0)
                codec.queueInputBuffer(i, 0, maxOf(n, 0), file.extractor.sampleTime, if (n < 0) 4 else 0); file.extractor.advance(); fed++ }
            val o = codec.dequeueOutputBuffer(info, 1000)
            if (o >= 0) {
                val f = codec.getOutputFormat(o); val b = codec.getOutputBuffer(o)!!.order(ByteOrder.LITTLE_ENDIAN)
                log("bytes out $f size ${info.size}")
                val stride = f.getInteger(MediaFormat.KEY_STRIDE, 320)
                val wide = info.size > 320 * 180 * 2
                for (row in 0..4) log("  y row $row: " + (0..7).map { c -> val at = (row * 36 + 18) * stride + (c * 40 + 20) * (if (wide) 2 else 1)
                    if (wide) b.getShort(at).toInt().and(0xFFFF).shr(6) else b.get(at).toInt() and 0xFF })
                done = true
            }
        }
        codec.release(); file.close()
        // Which kind of buffer goes to a surface, and what the CPU sees in it.
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            val reader = android.media.ImageReader.newInstance(320, 180, android.graphics.ImageFormat.PRIVATE, 2, android.hardware.HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE)
            val f2 = VideoFile.open(Fixtures.context, Fixtures.uri("hdr-av1"))
            val c2 = MediaCodec.createByCodecName(f2.decoder)
            c2.configure(f2.format, reader.surface, null, 0); c2.start()
            var shown = false; var n2 = 0
            while (!shown) {
                val i = if (n2 < 10) c2.dequeueInputBuffer(1000) else -1
                if (i >= 0) { val n = f2.extractor.readSampleData(c2.getInputBuffer(i)!!, 0)
                    c2.queueInputBuffer(i, 0, maxOf(n, 0), f2.extractor.sampleTime, if (n < 0) 4 else 0); f2.extractor.advance(); n2++ }
                val o = c2.dequeueOutputBuffer(info, 1000)
                if (o >= 0) { log("surface out ${c2.getOutputFormat(o)}"); c2.releaseOutputBuffer(o, true); shown = true }
            }
            Thread.sleep(500)
            reader.acquireLatestImage()?.use { im -> log("buffer format 0x${Integer.toHexString(im.hardwareBuffer!!.format)} dataspace ${if (android.os.Build.VERSION.SDK_INT >= 33) im.dataSpace else -1}") } ?: log("no image")
            c2.release(); f2.close(); reader.close()
        }
        val egl = Egl(); val renderer = FrameRenderer(Fixtures.context)
        log("gl ${GLES30.glGetString(GLES30.GL_RENDERER)} ext yuv ${GLES30.glGetString(GLES30.GL_EXTENSIONS).contains("EXT_YUV_target")}")
        ProjectStore(root).create("p", Timebase.FPS_30, Canvas(320, 180)).use { p ->
            val i = VideoFile.open(Fixtures.context, Fixtures.uri("hdr-av1")).use { it.read() }
            p.import(i.toJson(), i.index)
            for (frame in listOf(0L, 5L, 9L)) {
                log("frame $frame ${renderer.draw(p, p.state, frame)} ${renderer.problem?.message}")
                val px = ByteBuffer.allocateDirect(320 * 180 * 4)
                GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, renderer.canvas.framebuffer)
                GLES30.glReadPixels(0, 0, 320, 180, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, px)
                for (row in 0..4) log("  rgb row $row: " + (0..7).joinToString(" ") { c -> val at = ((179 - (row * 36 + 18)) * 320 + c * 40 + 20) * 4
                    (0..2).joinToString("") { "%02x".format(px.get(at + it)) } })
            }
        }
        renderer.close(); egl.close()
    }
}
