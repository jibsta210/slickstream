package com.slickstream.feature.player

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * Audio focus plus "headphones unplugged" for playback ExoPlayer can't manage itself: the libVLC
 * fallback, and multiview, where several players share one focus. Main thread only.
 */
class LocalAudioFocus(
    private val context: Context,
    private val onPause: () -> Unit,
    private val onResume: () -> Unit,
) {
    private val manager: AudioManager? = context.getSystemService(AudioManager::class.java)
    private var held = false
    private var receiverRegistered = false

    /** Paused by a call or an assistant; [onResume] follows when it ends. */
    var waitingToResume = false
        private set

    private val listener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                held = true
                if (waitingToResume) {
                    waitingToResume = false
                    onResume()
                }
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                release()
                onPause()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                held = false
                waitingToResume = true
                onPause()
            }
        }
    }

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            release()
            onPause()
        }
    }

    // Built only on Android 8+, where the class exists.
    private var request: AudioFocusRequest? = null

    /** Returns false when the system refuses, e.g. during a call: don't start playing. */
    fun acquire(): Boolean {
        if (held) return true
        val am = manager ?: return true
        val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val r = request ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build(),
                )
                .setOnAudioFocusChangeListener(listener)
                .build()
                .also { request = it }
            am.requestAudioFocus(r)
        } else {
            @Suppress("DEPRECATION")
            am.requestAudioFocus(listener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
        }
        held = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        // Refused during a call: stay ready for the end of it.
        if (held) waitingToResume = false
        if (held && !receiverRegistered) {
            ContextCompat.registerReceiver(
                context, noisyReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            receiverRegistered = true
        }
        return held
    }

    fun release() {
        if (receiverRegistered) {
            runCatching { context.unregisterReceiver(noisyReceiver) }
            receiverRegistered = false
        }
        if (held || waitingToResume) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                request?.let { manager?.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                manager?.abandonAudioFocus(listener)
            }
        }
        held = false
        waitingToResume = false
    }
}
