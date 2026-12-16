package com.edde746.plezy.shared

import com.edde746.plezy.shared.DisplayModeSelector.ModeInfo
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UhdSelectorMatrixTest {
  private val rates = listOf(23.976f, 24f, 25f, 29.97f, 30f, 50f, 59.94f, 60f)
  private val uhd = rates.mapIndexed { i, rate -> ModeInfo(100 + i, 3840, 2160, rate) }
  private val fhd = rates.mapIndexed { i, rate -> ModeInfo(200 + i, 1920, 1080, rate) }
  private val modes = uhd + fhd
  private val sources = listOf(3840 to 2160, 3840 to 1600, 4096 to 2160, 2880 to 2160)

  @Test
  fun uhdResolutionAndPreciseCadenceMatrix() {
    var cases = 0
    for (fps in rates) for ((width, height) in sources)
      for (active in listOf(fhd.first(), fhd.last(), uhd.last()))
      for (matchResolution in listOf(false, true))
      for (advertised in listOf(modes, modes.reversed())) {
        val selected = DisplayModeSelector.findBestMode(fps, active, advertised, width, height, matchResolution)
        assertNotNull(selected)
        val mode = selected!!.mode
        assertTrue("UHD resolution lost: $fps $width x $height, $active -> $mode", mode.width >= 3840 && mode.height >= 2160)
        val cadence = DisplayModeSelector.matchRefreshRate(mode.refreshRate, fps)
        assertNotNull(cadence)
        assertTrue("Fractional/integer cadence was mismatched: $fps -> ${mode.refreshRate}", abs(mode.refreshRate / cadence!!.multiple - fps) < 0.005f)
        cases++
      }
    assertEquals(384, cases)
    println("Passed $cases UHD resolution/cadence/mode-order combinations")
  }

  @Test
  fun resolutionOnlyKeepsRefreshRateWhenAvailable() {
    for (mode in fhd) {
      val selected = DisplayModeSelector.findBestMode(0f, mode, modes, 3840, 2160, false)
      assertEquals(3840, selected?.mode?.width)
      assertEquals(2160, selected?.mode?.height)
      assertEquals(mode.refreshRate, selected?.mode?.refreshRate)
    }
  }

  @Test
  fun exactAlreadyActiveUhdFilmModeIsRetained() {
    for (mode in uhd.take(2)) {
      assertEquals(mode, DisplayModeSelector.findBestMode(mode.refreshRate, mode, modes, 3840, 2160, false)?.mode)
    }
  }

  @Test
  fun fhdContentKeepsExisting1080pCadencePolicy() {
    val mode = fhd.first()
    assertEquals(mode, DisplayModeSelector.findBestMode(mode.refreshRate, mode, modes, 1920, 1080, false)?.mode)
  }
}
