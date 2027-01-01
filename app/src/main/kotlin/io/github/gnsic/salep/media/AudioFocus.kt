// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioFocusRequest
import android.media.AudioManager
import androidx.core.content.ContextCompat

/**
 * Lets only one app be heard at a time. Use it on the main thread.
 *
 * [onLost] is called there when a call comes in, when another app starts to play, or when
 * headphones are pulled out, so that the whole room does not listen.
 */
class AudioFocus(private val context: Context, private val onLost: () -> Unit) {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(ATTRIBUTES)
        .setWillPauseWhenDucked(true)
        .setOnAudioFocusChangeListener { if (it != AudioManager.AUDIOFOCUS_GAIN) onLost() }
        .build()
    private val unplugged = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = onLost()
    }
    private var isHeld = false

    /** Returns false if another app may not be interrupted, for example during a call. */
    fun take(): Boolean {
        if (isHeld) return true
        isHeld = manager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (isHeld) {
            ContextCompat.registerReceiver(
                context, unplugged, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }
        return isHeld
    }

    fun give() {
        if (!isHeld) return
        isHeld = false
        context.unregisterReceiver(unplugged)
        manager.abandonAudioFocusRequest(request)
    }
}
