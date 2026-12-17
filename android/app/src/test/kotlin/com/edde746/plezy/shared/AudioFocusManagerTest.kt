package com.edde746.plezy.shared

import android.app.Activity
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AudioFocusManagerTest {
  private var paused = false
  private var resumes = 0

  private fun manager(): AudioFocusManager {
    val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
    return AudioFocusManager(
      activity, Handler(Looper.getMainLooper()),
      onPause = { paused = true },
      onResume = { resumes++; paused = false },
      isPaused = { paused }
    )
  }

  private fun notify(manager: AudioFocusManager, change: Int) {
    val listener = AudioFocusManager::class.java.getDeclaredField("audioFocusChangeListener")
      .apply { isAccessible = true }.get(manager) as AudioManager.OnAudioFocusChangeListener
    listener.onAudioFocusChange(change)
  }

  @Test fun repeatedTransientLossPreservesResumeIntent() {
    val focus = manager()
    notify(focus, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
    notify(focus, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
    assertTrue(paused)
    assertTrue(focus.wasPlayingBeforeFocusLoss)
    notify(focus, AudioManager.AUDIOFOCUS_GAIN)
    notify(focus, AudioManager.AUDIOFOCUS_GAIN)
    assertFalse(paused)
    assertEquals(1, resumes)
  }

  @Test fun explicitPauseCancelsPendingResume() {
    val focus = manager()
    notify(focus, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
    focus.cancelPendingResume()
    notify(focus, AudioManager.AUDIOFOCUS_GAIN)
    assertTrue(paused)
    assertEquals(0, resumes)
  }

  @Test fun permanentLossDoesNotResumeOnLaterGain() {
    val focus = manager()
    notify(focus, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
    notify(focus, AudioManager.AUDIOFOCUS_LOSS)
    notify(focus, AudioManager.AUDIOFOCUS_GAIN)
    assertTrue(paused)
    assertEquals(0, resumes)
  }

  @Test fun originallyPausedPlaybackIsNotResumed() {
    val focus = manager()
    paused = true
    notify(focus, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
    notify(focus, AudioManager.AUDIOFOCUS_GAIN)
    assertTrue(paused)
    assertEquals(0, resumes)
  }
}
