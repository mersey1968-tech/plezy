package com.edde746.plezy.shared

import android.app.Activity
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.view.Display
import android.view.Window
import android.view.WindowManager
import java.util.WeakHashMap
import androidx.annotation.RequiresApi

class FrameRateManager(
  private val activity: Activity,
  private val handler: Handler,
  private val log: (String) -> Unit = { message -> PlayerDebugLog.d(TAG) { message } }
) {
  companion object {
    private const val TAG = "FrameRateManager"
    private const val DISPLAY_SETTLE_MS = 2000L
    private const val WATCHDOG_MARGIN_MS = 3000L

    // How long to let the HDR-exit commit land before restoring the refresh
    // rate. Restoring while the display is still signaling HDR folds the
    // HDR-exit and the mode change into one HDMI renegotiation, which some
    // sink chains take 8-30 s to complete (#2172); sequenced, the HDR
    // infoframe clear is free and the SDR mode switch takes ~1 s. The
    // player's surface teardown commits the HDR exit within ~50 ms of
    // dispose, so 400 ms covers it with margin even on a busy main thread.
    private const val HDR_EXIT_SETTLE_MS = 400L

    // Main-thread, window-wide ownership. A deferred restore belongs to
    // the window, not the disposed player core that originally requested it.
    private val windowOwners = WeakHashMap<Window, Any>()
    private val windowRestores = WeakHashMap<Window, Runnable>()
    private val restoreHandler by lazy { Handler(android.os.Looper.getMainLooper()) }
  }

  private var currentVideoFps: Float = 0f
  private var currentVideoWidth: Int = 0
  private var currentVideoHeight: Int = 0
  private var currentMatchResolution: Boolean = false
  private var displayListener: DisplayManager.DisplayListener? = null
  private var uhdObserver: DisplayManager.DisplayListener? = null
  private var lastObservedUhdModeId: Int? = null
  private var pendingSettleRunnable: Runnable? = null
  private var watchdogRunnable: Runnable? = null
  private var pendingCompletion: ((switched: Boolean) -> Unit)? = null

  // An identity token does not hold the Activity or Window alive.
  private val windowOwner = Any()

  private fun getDisplayManager(): DisplayManager = activity.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager

  // Request a display mode switch for the video's frame rate and/or, with
  // [matchResolution], its native resolution. Invokes [onComplete] once, either:
  // - immediately with `switched=false` when no switch is needed (no usable
  //   fps/resolution target, no matching mode, or already matching); or
  // - after our display reports the requested mode (other display changes are
  //   ignored) + [DISPLAY_SETTLE_MS] + the caller's [extraDelayMs], with
  //   `switched=true`; or
  // - via a watchdog if that event never arrives, so the caller doesn't hang.
  //
  // fps <= 0 with [matchResolution] requests a resolution-only switch that
  // keeps the refresh rate as close to the current one as possible.
  //
  // The caller is responsible for pausing playback before calling and resuming
  // it after [onComplete] fires.
  fun setVideoFrameRate(
    fps: Float,
    videoDurationMs: Long,
    extraDelayMs: Long,
    videoWidth: Int = 0,
    videoHeight: Int = 0,
    matchResolution: Boolean = false,
    preferShiningUhd: Boolean = false,
    onComplete: (switched: Boolean) -> Unit
  ) {
    // A new session's switch must not be clobbered by a still-pending
    // deferred restore from the previous session's teardown.
    firePendingCompletion("superseded", switched = false)
    claimDisplayWindow()
    stopUhdObserver()
    currentVideoFps = fps
    currentVideoWidth = videoWidth
    currentVideoHeight = videoHeight
    currentMatchResolution = matchResolution || DisplayModeSelector.isUhdSource(videoWidth, videoHeight)
    val hasResolutionTarget = currentMatchResolution && videoWidth > 0 && videoHeight > 0
    if (fps <= 0f && !hasResolutionTarget) {
      PlayerDebugLog.d(TAG) { "setVideoFrameRate: no usable target (fps=$fps, video=${videoWidth}x$videoHeight), skipping" }
      onComplete(false)
      return
    }

    log(
      "request fps=$fps, duration=${videoDurationMs}ms, extraDelayMs=$extraDelayMs, " +
        "video=${videoWidth}x$videoHeight, matchResolution=$currentMatchResolution, " +
        "API=${Build.VERSION.SDK_INT}, currentMode=${currentModeDescription()}"
    )

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
      setDisplayMode(fps, extraDelayMs, preferShiningUhd, onComplete)
      if (DisplayModeSelector.isUhdSource(videoWidth, videoHeight)) startUhdObserver()
    } else {
      onComplete(false)
    }
  }

  // [hdrActive]: the session was outputting HDR. The restore is then deferred
  // by [HDR_EXIT_SETTLE_MS] so the caller's surface teardown can commit the
  // HDR exit first — see [HDR_EXIT_SETTLE_MS] for why stacking them is slow.
  fun clearVideoFrameRate(hdrActive: Boolean = false) {
    PlayerDebugLog.d(TAG) { "clearVideoFrameRate(hdrActive=$hdrActive)" }
    resetDisplayTarget()
    stopUhdObserver()
    // Resolve any pending setVideoFrameRate future as "not switched" so
    // the Dart caller's await doesn't hang on player dispose.
    firePendingCompletion("clear", switched = false)
    val window = activity.window ?: return
    // An outgoing player may clear after a replacement has already claimed
    // the same window. Its teardown must never reset the replacement's mode.
    val owner = windowOwners[window]
    if (owner != null && owner !== windowOwner) return
    cancelPendingRestore(window)
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
    val preferredMode = window.attributes.preferredDisplayModeId
    if (preferredMode == 0) {
      windowOwners.remove(window)
      return
    }
    if (hdrActive) {
      windowOwners[window] = windowOwner
      val restore = Runnable {
        windowRestores.remove(window)
        if (windowOwners[window] === windowOwner) {
          windowOwners.remove(window)
          // Do not overwrite a mode applied by another window-level client.
          if (window.attributes.preferredDisplayModeId == preferredMode) {
            PlayerDebugLog.d(TAG) { "restoring default display mode after HDR exit" }
            restorePreferredDisplayMode()
          }
        }
      }
      windowRestores[window] = restore
      restoreHandler.postDelayed(restore, HDR_EXIT_SETTLE_MS)
    } else {
      windowOwners.remove(window)
      restorePreferredDisplayMode()
    }
  }

  private fun restorePreferredDisplayMode() {
    // preferredDisplayModeId persists on the window; restore the default.
    val window = activity.window ?: return
    val attrs = window.attributes ?: return
    // PlayerDebugLog, not [log]: reached after core dispose, when the Flutter-channel
    // logger is gone. The window attribute is what this restores; the
    // display lands on its default mode asynchronously, so the second line
    // names the mode still active at the point of the request.
    PlayerDebugLog.d(TAG) {
      "restorePreferredDisplayMode: preferredDisplayModeId=${attrs.preferredDisplayModeId} -> 0, " +
        "before currentMode=${currentModeDescription()}"
    }
    attrs.preferredDisplayModeId = 0
    window.attributes = attrs
    PlayerDebugLog.d(TAG) { "restorePreferredDisplayMode: applied, after currentMode=${currentModeDescription()}" }
  }

  private fun cancelPendingRestore(window: Window) {
    windowRestores.remove(window)?.let { restoreHandler.removeCallbacks(it) }
  }

  private fun claimDisplayWindow() {
    val window = activity.window ?: return
    cancelPendingRestore(window)
    windowOwners[window] = windowOwner
  }

  // Release pending callbacks/listener without restoring the display mode.
  // Used by player-core dispose paths so a backend handoff (e.g. ExoPlayer→MPV
  // audio fallback) doesn't clobber the just-applied refresh-rate switch —
  // window-scoped preferredDisplayModeId persists across the SurfaceView swap,
  // letting MPV inherit the rate without a second HDMI renegotiation.
  fun releasePending() {
    PlayerDebugLog.d(TAG) { "releasePending" }
    resetDisplayTarget()
    stopUhdObserver()
    firePendingCompletion("release", switched = false)
    // A handoff may inherit the pinned mode without requesting a new one.
    // Allow that backend to restore it later; retain a pending HDR restore.
    val window = activity.window ?: return
    if (windowOwners[window] === windowOwner && !windowRestores.containsKey(window)) {
      windowOwners.remove(window)
    }
  }

  private fun resetDisplayTarget() {
    currentVideoFps = 0f
    currentVideoWidth = 0
    currentVideoHeight = 0
    currentMatchResolution = false
  }

  private fun cancelPendingCallbacks() {
    pendingSettleRunnable?.let { handler.removeCallbacks(it) }
    watchdogRunnable?.let { handler.removeCallbacks(it) }
    pendingSettleRunnable = null
    watchdogRunnable = null
  }

  private fun firePendingCompletion(reason: String, switched: Boolean) {
    cancelPendingCallbacks()
    displayListener?.let {
      getDisplayManager().unregisterDisplayListener(it)
      displayListener = null
    }
    val cb = pendingCompletion ?: return
    pendingCompletion = null
    log("complete reason=$reason, switched=$switched, currentMode=${currentModeDescription()}")
    cb(switched)
  }

  private fun registerDisplayListener(
    fps: Float,
    targetModeId: Int,
    startModeId: Int,
    extraDelayMs: Long,
    requireTargetRaster: Boolean,
    onComplete: (switched: Boolean) -> Unit
  ) {
    pendingCompletion = onComplete
    val settleMs = DISPLAY_SETTLE_MS + extraDelayMs
    var settlingModeId: Int? = null

    fun observeMode() {
      if (pendingCompletion == null) return
      val matchingModeId = if (currentMatchesRequest(fps, targetModeId, startModeId, requireTargetRaster)) {
        currentDisplayMode()?.modeId
      } else null
      if (settlingModeId == matchingModeId) return

      pendingSettleRunnable?.let { handler.removeCallbacks(it) }
      pendingSettleRunnable = null
      settlingModeId = matchingModeId
      if (matchingModeId == null) return

      val settle = Runnable {
        if (currentMatchesRequest(fps, targetModeId, startModeId, requireTargetRaster) &&
          currentDisplayMode()?.modeId == matchingModeId
        ) {
          firePendingCompletion("display settled", switched = true)
        } else {
          // The target changed without an event; do not count it as settled.
          settlingModeId = null
          pendingSettleRunnable = null
          observeMode()
        }
      }
      pendingSettleRunnable = settle
      handler.postDelayed(settle, settleMs)
    }

    displayListener = object : DisplayManager.DisplayListener {
      override fun onDisplayAdded(displayId: Int) = Unit
      override fun onDisplayRemoved(displayId: Int) = Unit
      override fun onDisplayChanged(displayId: Int) {
        if (displayListener !== this) return
        if (displayId != (currentDisplay()?.displayId ?: Display.DEFAULT_DISPLAY)) return
        // Keep listening throughout the settle window. A return to the old
        // mode (or a different equivalent mode) invalidates that window.
        observeMode()
      }
    }
    getDisplayManager().registerDisplayListener(displayListener, handler)

    // If a change was not reported, poll once at the discovery deadline.
    // A silently landed target still needs a full settle; bound the total
    // wait so a flapping or ignored switch cannot strand the caller.
    val watchdog = Runnable {
      observeMode()
      if (settlingModeId == null) {
        firePendingCompletion("watchdog", switched = false)
      } else {
        val deadline = Runnable { firePendingCompletion("settle deadline", switched = false) }
        watchdogRunnable = deadline
        // An already queued settle at the same time runs first.
        handler.postDelayed(deadline, settleMs)
      }
    }
    watchdogRunnable = watchdog
    handler.postDelayed(watchdog, settleMs + WATCHDOG_MARGIN_MS)
  }

  // Whether the display left the mode the request started from and landed on
  // the requested one: the exact target, or — for a rate request — any mode
  // whose refresh presents [fps] (a TV may pick a different-but-equivalent
  // mode). For resolution matching (including the UHD guard), the alternate
  // mode must also have the requested raster. The start mode is never a match even when its rate is a multiple
  // of [fps]: the request exists because a better mode was selected over it.
  // A resolution-only request (fps <= 0) only counts the exact target.
  private fun currentMatchesRequest(fps: Float, targetModeId: Int, startModeId: Int, requireTargetRaster: Boolean): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return false
    val current = currentDisplayMode() ?: return false
    if (current.modeId == startModeId) return false
    if (current.modeId == targetModeId) return true
    val target = currentDisplay()?.supportedModes?.firstOrNull { it.modeId == targetModeId } ?: return false
    if (requireTargetRaster &&
      (current.physicalWidth != target.physicalWidth || current.physicalHeight != target.physicalHeight)
    ) return false
    return DisplayModeSelector.isEquivalentConfirmation(fps, target.toModeInfo(), current.toModeInfo())
  }

  /** Read-only, no HDMI request. The same selector decides whether repair
   * would improve UHD output; unavailable UHD modes never trigger a retry. */
  fun uhdCorrectionNeeded(fps: Float, width: Int, height: Int): Boolean? {
    if (!DisplayModeSelector.isUhdSource(width, height)) return false
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return null
    val display = currentDisplay() ?: return null
    val current = display.mode.toModeInfo()
    val supported = display.supportedModes ?: return null
    val target = DisplayModeSelector.findBestMode(fps, current, supported.map { it.toModeInfo() }, width, height, true)?.mode
      ?: return false
    if (target.width < 3840 || target.height < 2160 || target.modeId == current.modeId) return false
    if (target.width == current.width && target.height == current.height &&
      (if (fps > 0f) DisplayModeSelector.isEquivalentConfirmation(fps, target, current)
        else kotlin.math.abs(target.refreshRate - current.refreshRate) < 0.005f)
    ) return false
    return true
  }

  fun pendingUhdCorrectionNeeded(): Boolean? = uhdCorrectionNeeded(currentVideoFps, currentVideoWidth, currentVideoHeight)

  /**
   * Post-decode verification must not reopen HDMI on an already confirmed
   * pre-open UHD rate merely because early decoder FPS differs from the
   * source hint. A real raster mismatch, missing rate hint, or unconfirmed
   * pre-open mode still uses the native selector.
   */
  fun uhdCorrectionNeededAfterOpen(fps: Float, width: Int, height: Int): Boolean? {
    val current = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) currentDisplayMode() else null
    if (DisplayModeSelector.isUhdSource(width, height) && current != null &&
      current.physicalWidth >= 3840 && current.physicalHeight >= 2160 &&
      currentVideoFps > 0f && uhdCorrectionNeeded(currentVideoFps, width, height) == false
    ) return false
    return uhdCorrectionNeeded(fps, width, height)
  }

  // Passive observation after startup: log a changed/incorrect raster once
  // per display event. Never disturb a playing movie with repeated switches.
  private fun startUhdObserver() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
    lastObservedUhdModeId = currentDisplayMode()?.modeId
    uhdObserver = object : DisplayManager.DisplayListener {
      override fun onDisplayAdded(displayId: Int) = Unit
      override fun onDisplayRemoved(displayId: Int) = Unit
      override fun onDisplayChanged(displayId: Int) {
        if (displayId != (currentDisplay()?.displayId ?: Display.DEFAULT_DISPLAY)) return
        val mode = currentDisplayMode() ?: return
        if (mode.modeId == lastObservedUhdModeId) return
        lastObservedUhdModeId = mode.modeId
        if (pendingCompletion == null && pendingUhdCorrectionNeeded() == true) {
          log("UHD output changed after startup: ${describeMode(mode)}; no automatic repeated HDMI switch")
        }
      }
    }
    getDisplayManager().registerDisplayListener(uhdObserver, handler)
  }

  private fun stopUhdObserver() {
    uhdObserver?.let { getDisplayManager().unregisterDisplayListener(it) }
    uhdObserver = null
    lastObservedUhdModeId = null
  }

  private fun currentModeDescription(): String = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
    describeMode(currentDisplayMode())
  } else {
    "unavailable"
  }

  /**
   * The display's current mode and every mode it exposes, for the session
   * log. [setDisplayMode] logs the same list, but only when the user matches
   * frame rates; a report from a user who does not still needs to show what
   * the panel offered (#2255).
   */
  fun describeDisplay(): String {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return "modes unavailable"
    val display = currentDisplay() ?: return "display unavailable"
    val supported = display.supportedModes ?: return "current=${describeMode(display.mode)} modes unavailable"
    return "current=${describeMode(display.mode)} supported=${describeSupportedModes(supported)}"
  }

  @RequiresApi(Build.VERSION_CODES.M)
  private fun currentDisplay(): Display? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
    activity.display
  } else {
    @Suppress("DEPRECATION")
    (activity.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay
  }

  @RequiresApi(Build.VERSION_CODES.M)
  private fun currentDisplayMode(): Display.Mode? = currentDisplay()?.mode

  @RequiresApi(Build.VERSION_CODES.M)
  private fun describeMode(mode: Display.Mode?): String {
    if (mode == null) return "unknown"
    return "#${mode.modeId} ${mode.physicalWidth}x${mode.physicalHeight}@${mode.refreshRate}Hz"
  }

  @RequiresApi(Build.VERSION_CODES.M)
  private fun describeSupportedModes(modes: Array<Display.Mode>): String = modes.joinToString(prefix = "[", postfix = "]") { describeMode(it) }

  @RequiresApi(Build.VERSION_CODES.M)
  private fun Display.Mode.toModeInfo(): DisplayModeSelector.ModeInfo = DisplayModeSelector.ModeInfo(modeId, physicalWidth, physicalHeight, refreshRate)

  @RequiresApi(Build.VERSION_CODES.M)
  private fun setDisplayMode(fps: Float, extraDelayMs: Long, preferShiningUhd: Boolean, onComplete: (switched: Boolean) -> Unit) {
    log("setDisplayMode fps=$fps, matchResolution=$currentMatchResolution, preferShiningUhd=$preferShiningUhd")
    val display = currentDisplay()
    if (display == null) {
      log("display unavailable")
      onComplete(false)
      return
    }

    val supportedModes = display.supportedModes
    if (supportedModes == null) {
      log("supported display modes unavailable")
      onComplete(false)
      return
    }
    val currentMode = display.mode
    log("supported modes=${describeSupportedModes(supportedModes)}")

    val selection = DisplayModeSelector.findBestMode(
      fps,
      currentMode.toModeInfo(),
      supportedModes.map { it.toModeInfo() },
      currentVideoWidth,
      currentVideoHeight,
      currentMatchResolution,
      preferShiningUhd
    )
    if (selection == null) {
      // A panel that exposes no clean multiple of the content rate (a 60/50/30
      // Hz-only set for 23.976 fps) is the usual reason; name it so a report
      // separates "never asked" from "nothing to ask for".
      val cleanMultiple = supportedModes.any { DisplayModeSelector.matchRefreshRate(it.refreshRate, fps) != null }
      val lowestRate = supportedModes.minOfOrNull { it.refreshRate }
      log(
        "no matching display mode for ${fps}fps at ${currentMode.physicalWidth}x${currentMode.physicalHeight} " +
          "(video=${currentVideoWidth}x$currentVideoHeight, matchResolution=$currentMatchResolution)" +
          (if (cleanMultiple) "" else "; no exposed mode is a clean multiple of ${fps}fps") +
          " (lowest exposed rate=${lowestRate}Hz)"
      )
      onComplete(false)
      return
    }

    val modeToUse = supportedModes.firstOrNull { it.modeId == selection.mode.modeId }
    if (modeToUse == null) {
      log("selected mode #${selection.mode.modeId} disappeared from supported modes")
      onComplete(false)
      return
    }
    val window = activity.window
    if (modeToUse.modeId == currentMode.modeId) {
      // Nothing to switch, but the choice still has to be pinned: without an
      // app request the platform's own policy (idle timer, brightness zones,
      // thermal) is free to leave this mode mid-playback, and on a panel
      // whose modes switch seamlessly it does — 120 Hz for 23.976 fps came
      // and went on a Pixel 7 Pro, dragging the vo's release grid along
      // (#2361). clearVideoFrameRate restores the default, as after a switch.
      if (window != null && window.attributes.preferredDisplayModeId != modeToUse.modeId) {
        log("current mode already matches ${fps}fps (${selection.reason}), pinning it")
        window.attributes = window.attributes.apply { preferredDisplayModeId = modeToUse.modeId }
      } else {
        log("current mode already matches ${fps}fps (${selection.reason}), no switch needed")
      }
      onComplete(false)
      return
    }

    log("switching to ${describeMode(modeToUse)} for ${fps}fps (${selection.reason})")
    if (window == null) {
      log("window unavailable")
      onComplete(false)
      return
    }
    val requireTargetRaster = currentMatchResolution ||
      (preferShiningUhd && modeToUse.physicalWidth == 3840 && modeToUse.physicalHeight == 2160)
    registerDisplayListener(fps, modeToUse.modeId, currentMode.modeId, extraDelayMs, requireTargetRaster, onComplete)
    window.attributes = window.attributes.apply { preferredDisplayModeId = modeToUse.modeId }
  }
}
