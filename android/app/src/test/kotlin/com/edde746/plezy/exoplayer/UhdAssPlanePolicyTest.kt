package com.edde746.plezy.exoplayer

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UhdAssPlanePolicyTest {
  @Test fun nativeUhdWithoutAssRemovesPlane() {
    assertFalse(UhdAssPlanePolicy.keepPlane(3840, 2160, false))
    assertFalse(UhdAssPlanePolicy.keepPlane(3840, 1600, false))
    assertFalse(UhdAssPlanePolicy.keepPlane(4096, 1716, false))
  }
  @Test fun selectedAssRestoresPlane() {
    assertTrue(UhdAssPlanePolicy.keepPlane(3840, 2160, true))
  }
  @Test fun lowerResolutionAndUnknownKeepBaseline() {
    assertTrue(UhdAssPlanePolicy.keepPlane(1920, 1080, false))
    assertTrue(UhdAssPlanePolicy.keepPlane(1280, 720, false))
    assertTrue(UhdAssPlanePolicy.keepPlane(-1, -1, false))
    assertTrue(UhdAssPlanePolicy.keepPlane(3840, -1, false))
  }
}
