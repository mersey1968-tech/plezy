package com.edde746.plezy.shared

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler

class AudioFocusManager(
  context: Context,
  private val handler: Handler,
  private val onPause: () -> Unit,
  private val onResume: () -> Unit,
  private val isPaused: () -> Boolean,
  private val log: (String) -> Unit = { message -> PlayerDebugLog.d(TAG) { message } },
  private val contentType: Int = AudioAttributes.CONTENT_TYPE_MOVIE
) {
  companion object {
    private const val TAG = "AudioFocusManager"
  }

  private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
  private var audioFocusRequest: AudioFocusRequest? = null
  var wasPlayingBeforeFocusLoss: Boolean = false
    private set

  private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
    when (focusChange) {
      AudioManager.AUDIOFOCUS_GAIN -> {
        log("Focus gained")
        val resume = wasPlayingBeforeFocusLoss
        cancelPendingResume()
        if (resume) onResume()
      }
      AudioManager.AUDIOFOCUS_LOSS -> {
        log("Focus lost permanently")
        cancelPendingResume()
        onPause()
      }
      AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
        log("Focus lost transiently")
        // A second transient notification must not erase the intent saved
        // before the first notification paused playback.
        wasPlayingBeforeFocusLoss = wasPlayingBeforeFocusLoss || !isPaused()
        onPause()
      }
      AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
        log("Focus lost transiently (can duck)")
      }
    }
  }

  fun requestAudioFocus(): Boolean {
    PlayerDebugLog.d(TAG) { "Requesting audio focus" }

    val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(
          AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(contentType)
            .build()
        )
        .setOnAudioFocusChangeListener(audioFocusChangeListener, handler)
        .build()

      audioFocusRequest = focusRequest
      audioManager.requestAudioFocus(focusRequest)
    } else {
      @Suppress("DEPRECATION")
      audioManager.requestAudioFocus(
        audioFocusChangeListener,
        AudioManager.STREAM_MUSIC,
        AudioManager.AUDIOFOCUS_GAIN
      )
    }

    val granted = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    PlayerDebugLog.d(TAG) { "Audio focus request result: $result, granted: $granted" }
    return granted
  }

  fun abandonAudioFocus() {
    PlayerDebugLog.d(TAG) { "Abandoning audio focus" }

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
      audioFocusRequest = null
    } else {
      @Suppress("DEPRECATION")
      audioManager.abandonAudioFocus(audioFocusChangeListener)
    }

    cancelPendingResume()
  }

  fun cancelPendingResume() {
    wasPlayingBeforeFocusLoss = false
  }

  fun release() {
    abandonAudioFocus()
  }
}
