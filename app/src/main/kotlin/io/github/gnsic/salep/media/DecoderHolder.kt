// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import androidx.core.net.toUri
import io.github.gnsic.salep.core.Asset
import io.github.gnsic.salep.core.FrameIndex
import io.github.gnsic.salep.core.SavedProject
import java.io.Closeable

/**
 * Keeps one decoder open for each layer until it needs another video, because opening one is slow.
 *
 * Phones have few decoders, and none says how many. So when one can't be opened, or Android takes one
 * away, this closes the others, tries again and never opens that many any more. The layers then take
 * turns. That is slow, but every picture is the same. It never opens more than [mostDecoders].
 *
 * Use it on one thread that has an [Egl] context.
 */
class DecoderHolder(private val context: Context, private val mostDecoders: Int = Int.MAX_VALUE) : Closeable {
    /** An open decoder. [usedAt] counts calls, and [usedIn] counts frames. */
    private class Slot(val layer: Long, val index: FrameIndex, val decoder: VideoDecoder, var asset: Asset) {
        var usedAt = 0L
        var usedIn = 0L
    }

    private val events = HandlerThread("decoder events").apply { start() }
    private val eventHandler = Handler(events.looper)
    private val slots = ArrayList<Slot>()
    private var calls = 0L
    private var frame = 0L

    /** How many decoders can be open together, as far as is known. */
    var most = mostDecoders
        private set

    /** Decoders that the last frame did not need are the first to go. */
    fun beginFrame() {
        frame++
    }

    /** Throws [VideoException] if the video is gone or cannot be played. */
    fun decoderFor(project: SavedProject, asset: Asset, layer: Long = 0): VideoDecoder {
        val slot = slotFor(project, asset, layer)
        slot.usedAt = ++calls
        slot.usedIn = frame
        return slot.decoder
    }

    private fun slotFor(project: SavedProject, asset: Asset, layer: Long): Slot {
        var open: Slot? = null
        for (at in slots.indices) if (slots[at].layer == layer) open = slots[at]
        // Every edit makes new assets, so this one still has the same index.
        if (open != null && open.asset === asset) return open
        val index = project.index(asset.id)
            ?: throw VideoException(VideoException.UNREADABLE, "Asset ${asset.id} has no index")
        if (open != null && open.index === index) {
            open.asset = asset
            return open
        }
        close(layer)
        return open(asset, layer, index).also(slots::add)
    }

    private fun open(asset: Asset, layer: Long, index: FrameIndex): Slot {
        closeAll { it.usedIn < frame - 1 }
        // The layers come round in the same order, so the one that was used last is needed again last.
        while (slots.size >= most) closeAll { slot -> slot.usedAt == slots.maxOf { it.usedAt } }
        fun start() = Slot(layer, index, VideoDecoder(context, asset.uri.toUri(), index, eventHandler), asset)
        return try {
            start()
        } catch (error: VideoException) {
            val others = slots.size
            if (error.code != VideoException.UNSUPPORTED || others == 0) throw error
            closeAll { true }
            start().also { most = others }
        }
    }

    /**
     * Call this after a decoder has failed with [error]. Returns true if it may work now, because there
     * are fewer of them.
     */
    fun makeRoom(error: VideoException): Boolean {
        if (slots.size < 2 || error.cause !is IllegalStateException) return false
        most = slots.size - 1
        closeAll { true }
        return true
    }

    /** Needed after the decoder of a layer has failed, so that the next try starts with a new one. */
    fun close(layer: Long) = closeAll { it.layer == layer }

    /** Frees all of the phone's decoders. Another app may have needed them, so this forgets the limit. */
    fun release() {
        closeAll { true }
        most = mostDecoders
    }

    override fun close() {
        release()
        events.quit()
    }

    private inline fun closeAll(which: (Slot) -> Boolean) {
        for (at in slots.indices.reversed()) if (which(slots[at])) slots.removeAt(at).decoder.close()
    }
}
