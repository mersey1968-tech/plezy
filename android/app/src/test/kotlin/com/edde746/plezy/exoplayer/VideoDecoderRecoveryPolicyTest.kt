package com.edde746.plezy.exoplayer

import androidx.media3.common.PlaybackException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoDecoderRecoveryPolicyTest {

  @Test
  fun runtimeVideoDecoderFailuresAreRecoverable() {
    assertTrue(
      VideoDecoderRecoveryPolicy.isTransientVideoDecoderError(
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        isVideoRenderer = true
      )
    )
    assertTrue(
      VideoDecoderRecoveryPolicy.isTransientVideoDecoderError(
        PlaybackException.ERROR_CODE_DECODING_FAILED,
        isVideoRenderer = true
      )
    )
  }

  @Test
  fun formatAndNonVideoErrorsAreNotRecoverable() {
    assertFalse(
      VideoDecoderRecoveryPolicy.isTransientVideoDecoderError(
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        isVideoRenderer = true
      )
    )
    assertFalse(
      VideoDecoderRecoveryPolicy.isTransientVideoDecoderError(
        PlaybackException.ERROR_CODE_DECODING_FAILED,
        isVideoRenderer = false
      )
    )
  }

  @Test
  fun runtimeFailureRequiresAWarmDecoderAndAvailableBudgets() {
    assertFalse(
      VideoDecoderRecoveryPolicy.canRetryRuntimeFailure(
        hasRenderedVideoFrame = false,
        consecutiveAttempts = 0,
        totalAttempts = 0
      )
    )
    assertTrue(
      VideoDecoderRecoveryPolicy.canRetryRuntimeFailure(
        hasRenderedVideoFrame = true,
        consecutiveAttempts = 0,
        totalAttempts = 0
      )
    )
    assertFalse(
      VideoDecoderRecoveryPolicy.canRetryRuntimeFailure(
        hasRenderedVideoFrame = true,
        consecutiveAttempts = 1,
        totalAttempts = 1
      )
    )
    assertFalse(
      VideoDecoderRecoveryPolicy.canRetryRuntimeFailure(
        hasRenderedVideoFrame = true,
        consecutiveAttempts = 0,
        totalAttempts = VideoDecoderRecoveryPolicy.MAX_ATTEMPTS_PER_MEDIA
      )
    )
  }

  @Test
  fun coldUhdRetryIsOneShotAndOnlyForUnrenderedActiveUhdVod() {
    fun allowed(uhd: Boolean = true, rendered: Boolean = false, used: Boolean = false,
      play: Boolean = true, visible: Boolean = true, live: Boolean = false) =
      VideoDecoderRecoveryPolicy.canRetryColdUhdStartup(uhd, rendered, used, play, visible, live)
    assertTrue(allowed())
    assertFalse(allowed(uhd = false))
    assertFalse(allowed(rendered = true))
    assertFalse(allowed(used = true))
    assertFalse(allowed(play = false))
    assertFalse(allowed(visible = false))
    assertFalse(allowed(live = true))
  }

  @Test
  fun surfaceWaitOnlyAppliesToUnreadyUhdAndHasABoundedDeadline() {
    assertTrue(VideoDecoderRecoveryPolicy.waitForNativeUhdSurface(true, false, 0))
    assertTrue(VideoDecoderRecoveryPolicy.waitForNativeUhdSurface(true, false, 4999))
    assertFalse(VideoDecoderRecoveryPolicy.waitForNativeUhdSurface(true, false, 5000))
    assertFalse(VideoDecoderRecoveryPolicy.waitForNativeUhdSurface(true, true, 0))
    assertFalse(VideoDecoderRecoveryPolicy.waitForNativeUhdSurface(false, false, 0))
  }

  @Test
  fun coldUhdStallRequiresContinuousReadinessAndNoProgress() {
    val monitor = VideoDecoderRecoveryPolicy.ColdStartupStallMonitor()
    assertFalse(monitor.update(0, 1000, true, false))
    assertFalse(monitor.update(20000, 1000, true, true))
    assertFalse(monitor.update(25999, 1000, true, true))
    assertTrue(monitor.update(26000, 1000, true, true))
    assertFalse(monitor.update(26001, 1250, true, true))
    assertFalse(monitor.update(32001, 1250, false, true))
    assertFalse(monitor.update(50000, 1250, true, true))
    assertFalse(monitor.update(55999, 1250, true, true))
    assertTrue(monitor.update(56000, 1250, true, true))
  }

  @Test
  fun sustainedPlaybackRequiresAFrameAndForwardProgress() {
    assertFalse(
      VideoDecoderRecoveryPolicy.hasSustainedPlayback(
        hasRenderedFrame = false,
        isPlaying = true,
        recoveryPositionMs = 10_000,
        currentPositionMs = 13_000
      )
    )
    assertFalse(
      VideoDecoderRecoveryPolicy.hasSustainedPlayback(
        hasRenderedFrame = true,
        isPlaying = false,
        recoveryPositionMs = 10_000,
        currentPositionMs = 13_000
      )
    )
    assertFalse(
      VideoDecoderRecoveryPolicy.hasSustainedPlayback(
        hasRenderedFrame = true,
        isPlaying = true,
        recoveryPositionMs = 10_000,
        currentPositionMs = 12_999
      )
    )
    assertTrue(
      VideoDecoderRecoveryPolicy.hasSustainedPlayback(
        hasRenderedFrame = true,
        isPlaying = true,
        recoveryPositionMs = 10_000,
        currentPositionMs = 13_000
      )
    )
  }
}
