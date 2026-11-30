package com.jarvisvoice.app.util

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build

private const val TAG = "AudioFocusHelper"

/**
 * Audio focus for Jarvis speech output (defect 23).
 *
 * 4.21.7 never called `requestAudioFocus` anywhere, so Jarvis's voice
 * talked over music / other audio. Call [request] before speaking (offline
 * TTS and the live session's player) and [abandon] when done, so other
 * audio ducks while Jarvis talks.
 *
 * Uses [AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK]: Jarvis's reply is
 * transient, and other audio should duck (get quieter) rather than stop.
 * API 26+ uses [AudioFocusRequest]; older APIs use the legacy
 * `requestAudioFocus` call.
 */
class AudioFocusHelper(private val context: Context) {

    private val audioManager: AudioManager? =
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private var focusRequest: AudioFocusRequest? = null

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                JarvisLog.d(TAG, "audio focus lost (change=$change)")
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                JarvisLog.d(TAG, "audio focus gained")
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                JarvisLog.d(TAG, "audio focus ducked by another app")
            }
        }
    }

    /** Requests transient-may-duck focus. Returns true when focus was granted. */
    fun request(): Boolean {
        val manager = audioManager
        if (manager == null) {
            JarvisLog.w(TAG, "request: no AudioManager")
            return false
        }
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setOnAudioFocusChangeListener(focusChangeListener)
                    .build()
                val result = manager.requestAudioFocus(request)
                if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                    focusRequest = request
                    true
                } else {
                    JarvisLog.w(TAG, "request: AudioFocusRequest denied (result=$result)")
                    false
                }
            } else {
                @Suppress("DEPRECATION")
                val result = manager.requestAudioFocus(
                    focusChangeListener,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
                )
                if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                    true
                } else {
                    JarvisLog.w(TAG, "request: legacy requestAudioFocus denied (result=$result)")
                    false
                }
            }
        } catch (e: Exception) {
            JarvisLog.e(TAG, "request failed", e)
            false
        }
    }

    /** Releases focus previously granted by [request]; safe to call without a prior request. */
    fun abandon() {
        val manager = audioManager ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val request = focusRequest
                if (request != null) {
                    manager.abandonAudioFocusRequest(request)
                    focusRequest = null
                }
            } else {
                @Suppress("DEPRECATION")
                manager.abandonAudioFocus(focusChangeListener)
            }
        } catch (e: Exception) {
            JarvisLog.e(TAG, "abandon failed", e)
        }
    }
}
