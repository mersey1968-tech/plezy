package com.edde746.plezy.exoplayer

/** Isolate one unused composition layer only for native UHD. Unknown formats keep the baseline. */
internal object UhdAssPlanePolicy {
  fun keepPlane(width: Int, height: Int, assSelected: Boolean): Boolean {
    val nativeUhd = width > 0 && height > 0 && (width >= 3840 || height >= 2160)
    return !nativeUhd || assSelected
  }
}
