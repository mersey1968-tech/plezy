package com.edde746.plezy.exoplayer

import androidx.media3.common.PlaybackException

/**
 * Keeps runtime decoder recovery separate from genuine format incompatibility.
 *
 * A video format that has already rendered a frame is known to be supported. A
 * later decoder failure can therefore be retried in ExoPlayer before the
 * session falls back to mpv. Cold-start failures use their separate bounded recovery and normal fallback,
 * while consecutive and per-media caps prevent reload loops.
 */
internal object VideoDecoderRecoveryPolicy {
  const val MAX_CONSECUTIVE_ATTEMPTS = 1
  const val MAX_ATTEMPTS_PER_MEDIA = 3
  const val HEALTHY_PLAYBACK_PROGRESS_MS = 3000L

  fun isTransientVideoDecoderError(errorCode: Int, isVideoRenderer: Boolean): Boolean = isVideoRenderer &&
    (
      errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
        errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED
      )

  fun canRetryRuntimeFailure(
    hasRenderedVideoFrame: Boolean,
    consecutiveAttempts: Int,
    totalAttempts: Int
  ): Boolean = hasRenderedVideoFrame &&
    consecutiveAttempts < MAX_CONSECUTIVE_ATTEMPTS &&
    totalAttempts < MAX_ATTEMPTS_PER_MEDIA

  // Cold UHD startup is separate from the warm retry budget. One retry
  // keeps the exact native renderer/format without treating a slow source or
  // a deliberately paused title as a decoder failure.
  fun canRetryColdUhdStartup(
    isUhd: Boolean,
    hasRenderedVideoFrame: Boolean,
    retryUsed: Boolean,
    playRequested: Boolean,
    visible: Boolean,
    isLive: Boolean
  ): Boolean = isUhd && !hasRenderedVideoFrame && !retryUsed && playRequested && visible && !isLive

  const val NATIVE_SURFACE_WAIT_MS = 5_000L

  fun waitForNativeUhdSurface(isUhd: Boolean, surfaceValid: Boolean, elapsedMs: Long): Boolean =
    isUhd && !surfaceValid && elapsedMs < NATIVE_SURFACE_WAIT_MS

  /**
   * A cold native UHD renderer may never reach STATE_READY, or may be READY
   * without an advancing clock. Measure a continuous window of proven data
   * readiness, not time spent fetching media, paused, or behind HDMI.
   */
  internal class ColdStartupStallMonitor {
    private var sinceMs: Long? = null
    private var baselineMs: Long = 0L

    fun reset() {
      sinceMs = null
      baselineMs = 0L
    }

    fun update(nowMs: Long, positionMs: Long, eligible: Boolean, dataReady: Boolean): Boolean {
      if (!eligible || !dataReady) {
        reset()
        return false
      }
      val since = sinceMs
      if (since == null || kotlin.math.abs(positionMs - baselineMs) >= 250L) {
        sinceMs = nowMs
        baselineMs = positionMs
        return false
      }
      return nowMs - since >= 6_000L
    }
  }

  fun hasSustainedPlayback(
    hasRenderedFrame: Boolean,
    isPlaying: Boolean,
    recoveryPositionMs: Long,
    currentPositionMs: Long
  ): Boolean = hasRenderedFrame &&
    isPlaying &&
    currentPositionMs - recoveryPositionMs >= HEALTHY_PLAYBACK_PROGRESS_MS
}
