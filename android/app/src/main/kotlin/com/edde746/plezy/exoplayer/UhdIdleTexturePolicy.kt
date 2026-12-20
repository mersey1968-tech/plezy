package com.edde746.plezy.exoplayer

internal object UhdIdleTexturePolicy {
  fun mayHide(idle: Boolean, width: Int, height: Int, nativePlaying: Boolean): Boolean =
    idle && nativePlaying && width > 0 && height > 0 && (width >= 3840 || height >= 2160)
}
