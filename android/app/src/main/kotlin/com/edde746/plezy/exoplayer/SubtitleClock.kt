package com.edde746.plezy.exoplayer

/** Content time used by both bitmap/text cues and the ASS overlay.
 * Positive user delay holds subtitles back; negative delay advances them.
 * The ASS-only video-layer latency compensation is separate from dialogue offset.
 * Do not change the video release timestamp or the audio clock.
 */
internal object SubtitleClock {
  fun contentTimeUs(videoPositionUs: Long, subtitleDelayUs: Long, videoLatencyUs: Long = 0L): Long =
    videoPositionUs - subtitleDelayUs - videoLatencyUs
}
