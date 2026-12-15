package com.edde746.plezy.exoplayer

import org.junit.Assert.assertEquals
import org.junit.Test

class SubtitleClockTest {
  @Test fun alignedCuesRemainAligned() {
    assertEquals(5_000_000L, SubtitleClock.contentTimeUs(5_000_000L, 0L))
  }
  @Test fun positiveOffsetDelaysCues() {
    assertEquals(3_000_000L, SubtitleClock.contentTimeUs(5_000_000L, 2_000_000L))
  }
  @Test fun negativeOffsetAdvancesCues() {
    assertEquals(7_000_000L, SubtitleClock.contentTimeUs(5_000_000L, -2_000_000L))
  }
  @Test fun assLayerCompensationDoesNotAlterUserOffset() {
    assertEquals(4_458_292L, SubtitleClock.contentTimeUs(5_000_000L, 500_000L, 41_708L))
    assertEquals(5_458_292L, SubtitleClock.contentTimeUs(5_000_000L, -500_000L, 41_708L))
  }
  @Test fun delayedOpeningCueDoesNotAppearEarly() {
    assertEquals(-1_500_000L, SubtitleClock.contentTimeUs(500_000L, 2_000_000L))
  }
  @Test fun sameClockTransformAfterForwardAndBackwardSeek() {
    assertEquals(59_750_000L, SubtitleClock.contentTimeUs(60_000_000L, 250_000L))
    assertEquals(4_750_000L, SubtitleClock.contentTimeUs(5_000_000L, 250_000L))
  }
  @Test fun longProgramUsesMicrosecondsWithoutIntOverflow() {
    assertEquals(10_799_750_000L, SubtitleClock.contentTimeUs(10_800_000_000L, 250_000L))
  }
}
