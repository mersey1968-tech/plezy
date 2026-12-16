package com.edde746.plezy.shared

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UhdModeConfirmationTest {
  private val start = MockDisplayMode(1, 1920, 1080, 60f)
  private val wrong = MockDisplayMode(2, 1920, 1080, 23.976f)
  private val target = MockDisplayMode(3, 3840, 2160, 23.976f)
  private val equivalent = MockDisplayMode(4, 3840, 2160, 23.976f)
  private val wrongRate = MockDisplayMode(5, 3840, 2160, 50f)
  private val display = MockDisplay(arrayOf(start, wrong, target, equivalent, wrongRate))

  private fun check(mode: MockDisplayMode?, requireResolution: Boolean = true, fps: Float = 23.976f, d: MockDisplay? = display) =
    ModeConfirmationHarness(requireResolution, mode, d).confirms(fps, target.modeId, start.modeId)

  @Test fun rejectsCorrectCadenceAtWrong1080pResolution() = assertFalse(check(wrong))
  @Test fun acceptsActualRequestedUhdMode() = assertTrue(check(target))
  @Test fun acceptsEquivalentUhdMode() = assertTrue(check(equivalent))
  @Test fun rejectsUhdModeWithIncompatibleCadence() = assertFalse(check(wrongRate))
  @Test fun rejectsUnchangedStartMode() = assertFalse(check(start))
  @Test fun rejectsUnknownCurrentDisplayMode() = assertFalse(check(null))
  @Test fun rejectsEquivalentModeIfTargetSizeCannotBeRead() = assertFalse(check(equivalent, d = null))
  @Test fun preservesLegacyEquivalentRateWhenResolutionMatchingIsDisabled() = assertTrue(check(wrong, requireResolution = false))
  @Test fun resolutionOnlyRequestAcceptsRequestedMode() = assertTrue(check(target, fps = 0f))
  @Test fun resolutionOnlyRequestRejectsOtherMode() = assertFalse(check(equivalent, fps = 0f))
}
