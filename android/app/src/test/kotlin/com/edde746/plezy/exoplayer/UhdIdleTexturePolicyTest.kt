package com.edde746.plezy.exoplayer

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UhdIdleTexturePolicyTest {
  @Test fun nativeUhdIdleOnly() {
    assertTrue(UhdIdleTexturePolicy.mayHide(true, 3840, 2160, true))
    assertTrue(UhdIdleTexturePolicy.mayHide(true, 3840, 1600, true))
    assertFalse(UhdIdleTexturePolicy.mayHide(true, 1920, 1080, true))
    assertFalse(UhdIdleTexturePolicy.mayHide(true, 1280, 720, true))
    assertFalse(UhdIdleTexturePolicy.mayHide(true, 3840, 0, true))
    assertFalse(UhdIdleTexturePolicy.mayHide(false, 3840, 2160, true))
    assertFalse(UhdIdleTexturePolicy.mayHide(true, 3840, 2160, false))
  }
}
