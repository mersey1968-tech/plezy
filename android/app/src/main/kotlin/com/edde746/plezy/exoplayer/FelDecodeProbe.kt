package com.edde746.plezy.exoplayer

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.nio.ByteOrder

/** Bounded, native-P7-only experiment. Never renders EL or changes BL output. */
internal class FelDecodeProbe {
  private data class Au(val bytes: ByteArray, val pts: Long)
  private val lock = Any()
  private val parameterSets = mutableMapOf<Int, ByteArray>()
  private val samples = ArrayList<Au>()
  private var bytes = 0
  private var started = false
  private var finished = false
  @Volatile var status = "Collecting EL access units"
    private set
  @Volatile var decoderName = ""
    private set
  @Volatile var captured = 0
    private set
  @Volatile var decoded = 0
    private set
  @Volatile var matched = 0
    private set
  @Volatile var elapsedMs = 0L
    private set

  fun collect(data: ByteArray, offset: Int, length: Int, pts: Long) {
    synchronized(lock) {
      if (finished || samples.size >= 72 || bytes >= 12 * 1024 * 1024 || length < 4) return
      val end = offset + length
      val au = ByteArrayOutputStream()
      var vcl = false
      var randomAccess = false
      fun nal(start: Int, stop: Int) {
        if (stop - start < 4 || ((data[start].toInt() ushr 1) and 63) != 63) return
        val inner = start + 2
        val type = (data[inner].toInt() ushr 1) and 63
        if (type in 32..34) {
          parameterSets[type] = byteArrayOf(0, 0, 0, 1) + data.copyOfRange(inner, stop)
        }
        if (type <= 31) vcl = true
        if (type in 16..23) randomAccess = true
        au.write(byteArrayOf(0, 0, 0, 1))
        au.write(data, inner, stop - inner)
      }
      fun startCode(i: Int): Int {
        if (i + 2 >= end || data[i].toInt() != 0 || data[i+1].toInt() != 0) return 0
        if (data[i+2].toInt() == 1) return 3
        if (i + 3 < end && data[i+2].toInt() == 0 && data[i+3].toInt() == 1) return 4
        return 0
      }
      if (startCode(offset) != 0) {
        var i = offset
        while (i < end) {
          val sc = startCode(i)
          if (sc == 0) { i++; continue }
          val from = i + sc
          var next = from
          while (next < end && startCode(next) == 0) next++
          nal(from, next)
          i = next
        }
      } else {
        var i = offset
        while (i + 4 <= end) {
          val n = ((data[i].toInt() and 255) shl 24) or ((data[i+1].toInt() and 255) shl 16) or ((data[i+2].toInt() and 255) shl 8) or (data[i+3].toInt() and 255)
          if (n <= 0 || n > end - i - 4) break
          nal(i+4, i+4+n)
          i += 4+n
        }
      }
      if (!vcl || (samples.isEmpty() && (!randomAccess || parameterSets.size != 3))) return
      val payload = au.toByteArray()
      if (bytes + payload.size > 12 * 1024 * 1024) return
      samples.add(Au(payload, pts))
      bytes += payload.size
      captured = samples.size
    }
  }

  // Called only after playback has rendered frames. A short independent decoder
  // test uses original EL access units and their source presentation timestamps.
  fun start() {
    synchronized(lock) {
      if (started || finished) return
      started = true
    }
    Thread({ runProbe() }, "Reflite-FEL-probe").apply { isDaemon = true; start() }
  }

  fun cancel() {
    synchronized(lock) { finished = true; samples.clear() }
  }

  // Only interpret pixels when Android exposes a documented image layout.
  // P010 uses 16-bit little-endian words with the ten significant bits at the top.
  // Unknown vendor buffers are fingerprinted but never treated as 10-bit samples.
  private class PixelReadback {
    var images = 0
    var tenBit = 0
    var eightBit = 0
    var raw = 0
    var lowBits = 0
    var hash = 1L
    var layout = "unknown"
    var lo = 1024
    var hi = -1
    fun inspect(codec: MediaCodec, index: Int, pts: Long) {
      try {
        val fmt = codec.getOutputFormat(index)
        val color = if (fmt.containsKey(MediaFormat.KEY_COLOR_FORMAT)) fmt.getInteger(MediaFormat.KEY_COLOR_FORMAT) else -1
        layout = "cf=0x" + Integer.toHexString(color)
        val image = try { codec.getOutputImage(index) } catch (_: Exception) { null }
        if (image != null) {
          try {
            val p010 = image.format == 54
            val yuv8 = image.format == 35
            val crop = image.cropRect
            layout = "${image.width}x${image.height} " + when {
              p010 -> "P010"
              yuv8 -> "YUV420-8"
              else -> "image=${image.format}"
            }
            if (p010 || yuv8) {
              val planes = image.planes
              val bytesPerSample = if (p010) 2 else 1
              var read = 0
              for (pi in planes.indices.take(3)) {
                val plane = planes[pi]
                val buffer = plane.buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
                val base = buffer.position()
                val scale = if (pi == 0) 1 else 2
                val width = crop.width() / scale
                val height = crop.height() / scale
                if (width < 1 || height < 1 || plane.pixelStride < bytesPerSample) continue
                for (gy in 0 until 8) for (gx in 0 until 8) {
                  val x = crop.left / scale + gx * (width - 1) / 7
                  val y = crop.top / scale + gy * (height - 1) / 7
                  val pos = base.toLong() + y.toLong() * plane.rowStride + x.toLong() * plane.pixelStride
                  if (pos < base || pos + bytesPerSample > buffer.limit()) continue
                  val value = if (p010) (buffer.getShort(pos.toInt()).toInt() and 65535) ushr 6
                    else buffer.get(pos.toInt()).toInt() and 255
                  if (p010 && (value and 3) != 0) lowBits++
                  if (pi == 0) { lo = minOf(lo, value); hi = maxOf(hi, value) }
                  hash = (hash * 31 + value + pi) and 0xffffffffL
                  read++
                }
              }
              if (read > 0) {
                images++
                if (p010) tenBit++ else eightBit++
                hash = (hash * 31 + pts) and 0xffffffffL
                return
              }
            }
          } finally { image.close() }
        }
      } catch (_: Exception) { /* Readback unavailable; keep counting decoded frames. */ }
      try {
        val b = codec.getOutputBuffer(index)?.duplicate() ?: return
        val n = b.remaining()
        if (n <= 0) return
        for (i in 0 until minOf(n, 128)) {
          val off = (i.toLong() * (n - 1) / maxOf(1, minOf(n, 128) - 1)).toInt()
          hash = (hash * 31 + (b.get(b.position() + off).toInt() and 255)) and 0xffffffffL
        }
        raw++
      } catch (_: Exception) { }
    }
    fun report(): String = "$layout | P010 $tenBit / 8b $eightBit / raw $raw | " +
      "Y " + (if (hi >= 0) "$lo-$hi" else "n/a") + " | low2 $lowBits | #" + hash.toString(16)
  }

  private fun runProbe() {
    var codec: MediaCodec? = null
    try {
      val collectDeadline = SystemClock.elapsedRealtime() + 3500
      while (SystemClock.elapsedRealtime() < collectDeadline) {
        if (synchronized(lock) { finished || samples.size >= 48 }) break
        Thread.sleep(40)
      }
      val snapshot = synchronized(lock) {
        if (finished) return
        finished = true
        val aus = samples.toList()
        samples.clear()
        Pair(aus, (32..34).mapNotNull { parameterSets[it] }.fold(ByteArray(0)) { a, b -> a + b })
      }
      val aus = snapshot.first
      if (aus.isEmpty()) { status = "No complete EL keyframe / parameter sets"; return }
      val name = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.firstOrNull {
        !it.isEncoder && it.name.contains("nvidia", true) &&
          !it.name.contains("secure", true) && it.supportedTypes.any { t -> t.equals("video/hevc", true) }
      }?.name
      if (name == null) { status = "No NVIDIA HEVC decoder found"; return }
      decoderName = name
      status = "Decoding EL"
      val format = MediaFormat.createVideoFormat("video/hevc", 1920, 1080)
      format.setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(snapshot.second))
      format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, aus.maxOf { it.bytes.size }.coerceAtLeast(256 * 1024))
      // Only request P010 when this exact decoder advertises it. Preserve the
      // known working #57 default path otherwise, including on older Shield OS.
      val advertisesP010 = try {
        MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.first { it.name == name }
          .getCapabilitiesForType("video/hevc").colorFormats.contains(54)
      } catch (_: Exception) { false }
      var c = MediaCodec.createByCodecName(name)
      codec = c
      if (advertisesP010) {
        try {
          format.setInteger(MediaFormat.KEY_COLOR_FORMAT, 54)
          c.configure(format, null, null, 0)
          c.start()
        } catch (_: Exception) {
          try { c.release() } catch (_: Exception) {}
          val fallback = MediaFormat.createVideoFormat("video/hevc", 1920, 1080)
          fallback.setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(snapshot.second))
          fallback.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, aus.maxOf { it.bytes.size }.coerceAtLeast(256 * 1024))
          c = MediaCodec.createByCodecName(name)
          codec = c
          c.configure(fallback, null, null, 0)
          c.start()
        }
      } else {
        c.configure(format, null, null, 0)
        c.start()
      }
      val readback = PixelReadback()
      val start = SystemClock.elapsedRealtime()
      val deadline = start + 6500
      val info = MediaCodec.BufferInfo()
      val pendingPts = HashMap<Long, Int>()
      var index = 0
      var eos = false
      while (SystemClock.elapsedRealtime() < deadline) {
        if (!eos) {
          val input = c.dequeueInputBuffer(0)
          if (input >= 0) {
            if (index < aus.size) {
              val sample = aus[index++]
              val buf = c.getInputBuffer(input) ?: error("No input buffer")
              buf.clear()
              if (buf.remaining() < sample.bytes.size) error("EL access unit too large")
              buf.put(sample.bytes)
              c.queueInputBuffer(input, 0, sample.bytes.size, sample.pts, 0)
              pendingPts[sample.pts] = (pendingPts[sample.pts] ?: 0) + 1
            } else {
              c.queueInputBuffer(input, 0, 0, aus.last().pts + 1, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
              eos = true
            }
          }
        }
        val out = c.dequeueOutputBuffer(info, 10000)
        if (out >= 0) {
          val end = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
          if (info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
            decoded++
            readback.inspect(c, out, info.presentationTimeUs)
            val count = pendingPts[info.presentationTimeUs] ?: 0
            if (count > 0) { matched++; pendingPts[info.presentationTimeUs] = count - 1 }
          }
          c.releaseOutputBuffer(out, false)
          if (end) break
        }
      }
      elapsedMs = SystemClock.elapsedRealtime() - start
      status = if (decoded > 0) readback.report() else "No EL frames returned"
    } catch (e: Exception) {
      status = "EL decoder failed: ${e.javaClass.simpleName}: ${e.message.orEmpty().take(100)}"
    } finally {
      try { codec?.release() } catch (_: Exception) {}
      synchronized(lock) { finished = true; samples.clear() }
    }
  }
}
