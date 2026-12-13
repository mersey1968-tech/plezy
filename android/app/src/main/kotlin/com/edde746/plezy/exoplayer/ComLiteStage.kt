package com.edde746.plezy.exoplayer

import android.hardware.HardwareBuffer
import android.media.Image
import android.opengl.GLES30
import androidx.annotation.Keep

@Keep
internal object ComLiteNative {
    val loaded = try { System.loadLibrary("fel_gpu_probe"); true } catch (_: Throwable) { false }
    external fun mapping(nal: ByteArray): FloatArray?
    external fun create(): Long
    external fun lastError(): String
    external fun upload(handle: Long, mapping: FloatArray, lut: IntArray?, enabled: Boolean): Int
    external fun draw(handle: Long, bl: HardwareBuffer, el: HardwareBuffer, transforms: FloatArray): Int
    external fun destroy(handle: Long)
}

/**
 * Single GL-thread stage. Both input Images must be acquired from raw 10-bit
 * decoder surfaces and retained until the returned GL fence is signalled.
 * No display route is selected here: the framebuffer contains reconstructed
 * component codes, not RGB or a Dolby Vision transport signal.
 */
@androidx.annotation.RequiresApi(28)
internal class ComLiteStage : AutoCloseable {
    internal data class Mapping(val coeffs: FloatArray, val lut: IntArray)
    private val cache = HashMap<Int, Mapping>()
    private var uploaded: Mapping? = null
    private var handle = if (ComLiteNative.loaded) ComLiteNative.create() else -1L
    val available: Boolean get() = handle > 0
    val failure: String get() = if (!ComLiteNative.loaded) "native library load failed" else "code $handle: " + ComLiteNative.lastError().replace('\n', ' ').take(200)

    // Resolve in bitstream order, not presentation order. Bind the returned
    // immutable mapping object to the matching AU PTS before decoder reorder.
    fun resolve(nal: ByteArray): Mapping? {
        if (!available || !FelLiteNative.loaded) return null
        val raw = FelLiteNative.lut(nal) ?: return null
        if (raw.size < 2 || raw[1] !in 0..15) return null
        return when (raw[0]) {
            1 -> {
                if (raw.size != 3074) return null
                val coeffs = ComLiteNative.mapping(nal) ?: run {
                    cache.remove(raw[1]); return null
                }
                if (coeffs.size != 726 || coeffs.any { !it.isFinite() }) {
                    cache.remove(raw[1]); return null
                }
                val lut = raw.copyOfRange(2, raw.size)
                val old = cache[raw[1]]
                if (old != null && old.coeffs.contentEquals(coeffs) && old.lut.contentEquals(lut)) old
                else Mapping(coeffs, lut).also { cache[raw[1]] = it }
            }
            2 -> cache[raw[1]]
            else -> null // MEL / disabled / unsupported: caller must retain native path
        }
    }

    /**
     * Draw into caller's current high precision framebuffer. Return a GL
     * fence, or 0 on failure. The caller owns Image lifetime, and must wait
     * or poll the fence before closing either Image. No CPU pixel transfer.
     * Raw precision and chroma siting must be established by the caller.
     */
    fun draw(bl: Image, el: Image, mapping: Mapping, transforms: FloatArray): Long {
        if (!available || bl.timestamp != el.timestamp || transforms.size != 8 ||
            transforms.any { !it.isFinite() }) return 0
        if (uploaded !== mapping) {
            if (ComLiteNative.upload(handle, mapping.coeffs, mapping.lut, true) != 0) {
                uploaded = null
                return 0
            }
            uploaded = mapping
        }
        val b = bl.hardwareBuffer ?: return 0
        try {
            val e = el.hardwareBuffer ?: return 0
            try {
                if (ComLiteNative.draw(handle, b, e, transforms) != 0) {
                    // Native draw may have submitted GPU work before reporting
                    // an error. Do not permit the caller to release inputs early.
                    GLES30.glFinish()
                    return 0
                }
                val fence = GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0)
                if (fence == 0L) GLES30.glFinish() else GLES30.glFlush()
                return fence
            } finally { e.close() }
        } finally { b.close() }
    }

    // Call on the owning GL thread when playback is flushed or closed.
    fun reset() { cache.clear(); uploaded = null }
    override fun close() {
        reset()
        if (handle > 0) ComLiteNative.destroy(handle)
        handle = 0
    }
}
