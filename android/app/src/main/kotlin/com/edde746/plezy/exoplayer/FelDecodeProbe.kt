package com.edde746.plezy.exoplayer

import android.media.MediaCodec
import android.media.ImageReader
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.nio.ByteOrder
import android.hardware.HardwareBuffer
import androidx.annotation.Keep

@Keep
internal object FelGpuNative {
  val loaded = try { System.loadLibrary("fel_gpu_probe"); true } catch (_: Throwable) { false }
  external fun sample(buffer: HardwareBuffer): IntArray
  external fun reference(units: Array<ByteArray>, times: LongArray, csd: ByteArray): LongArray
}

@Keep
internal object FelLiteNative {
  val loaded = try { System.loadLibrary("dovi_bridge"); true } catch (_: Throwable) { false }
  external fun lut(nal: ByteArray): IntArray?
}

/** Bounded, native-P7-only experiment. Never renders EL or changes BL output. */
internal class FelDecodeProbe {
  private data class Au(val bytes: ByteArray, val pts: Long, val rpu: ByteArray?)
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
      var rpu: ByteArray? = null
      fun nal(start: Int, stop: Int) {
        if (stop - start < 4) return
        val outer = (data[start].toInt() ushr 1) and 63
        if (outer == 62 && stop - start <= 8192) {
          rpu = data.copyOfRange(start, stop)
          return
        }
        if (outer != 63) return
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
      samples.add(Au(payload, pts, rpu))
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

  // SPS bit depths are coded as ue(v) values after dimensions and conformance window.
  // Parse the original EL SPS, not the Android output format or Main10 capability.
  private fun sourceDepth(sps: ByteArray?): String {
    if (sps == null || sps.size < 8) return "?"
    return try {
      val rbsp = ByteArrayOutputStream()
      var zeros = 0
      for (i in 6 until sps.size) {
        val v = sps[i].toInt() and 255
        if (zeros >= 2 && v == 3) { zeros = 0; continue }
        rbsp.write(v)
        zeros = if (v == 0) zeros + 1 else 0
      }
      val data = rbsp.toByteArray()
      var pos = 0
      fun bits(n: Int): Int {
        require(n in 0..30 && pos + n <= data.size * 8)
        var v = 0
        repeat(n) { v = (v shl 1) or ((data[pos / 8].toInt() ushr (7 - pos % 8)) and 1); pos++ }
        return v
      }
      fun skip(n: Int) { require(pos + n <= data.size * 8); pos += n }
      fun ue(): Int {
        var n = 0
        while (bits(1) == 0) { n++; require(n < 30) }
        return (1 shl n) - 1 + bits(n)
      }
      skip(4)
      val sub = bits(3)
      skip(1)
      skip(96) // general profile_tier_level including general_level_idc
      val profile = BooleanArray(sub)
      val level = BooleanArray(sub)
      for (i in 0 until sub) { profile[i] = bits(1) != 0; level[i] = bits(1) != 0 }
      if (sub > 0) skip((8 - sub) * 2)
      for (i in 0 until sub) { if (profile[i]) skip(88); if (level[i]) skip(8) }
      ue() // sps_seq_parameter_set_id
      val chroma = ue()
      require(chroma in 0..3)
      if (chroma == 3) skip(1)
      val w = ue()
      val h = ue()
      if (bits(1) != 0) repeat(4) { ue() }
      val y = ue() + 8
      val c = ue() + 8
      require(w > 0 && h > 0 && y in 8..16 && c in 8..16)
      "$y/$c"
    } catch (_: Exception) { "?" }
  }

  // Parse mapping in input/decode order, then associate it with presentation timestamps.
  // Never substitute a previous frame's table unless the RPU explicitly references its ID.
  private class ResidualTables(aus: List<Au>) {
    val byPts = HashMap<Long, IntArray>()
    var fresh = 0
    var reused = 0
    var disabled = 0
    var missing = 0
    var refSamples = 0
    var refNonzero = 0
    var refMin = 0
    var refMax = 0
    var gpuSamples = 0
    var gpuExact = 0
    init {
      val byId = HashMap<Int, IntArray>()
      for (au in aus) {
        val nal = au.rpu
        val raw = if (nal != null && FelLiteNative.loaded) try {
          FelLiteNative.lut(nal)
        } catch (_: Throwable) { null } else null
        when {
          raw == null || raw.size < 2 -> missing++
          raw[0] == 1 && raw.size == 3074 -> {
            val table = raw.copyOfRange(2, raw.size)
            byId[raw[1]] = table
            byPts[au.pts] = table
            fresh++
          }
          raw[0] == 2 -> {
            val table = byId[raw[1]]
            if (table == null) missing++ else { byPts[au.pts] = table; reused++ }
          }
          raw[0] == 3 -> disabled++
          else -> missing++
        }
      }
    }
    fun inspectReference(pts: Long, codes: LongArray) {
      val table = byPts[pts] ?: return
      for (code in codes) {
        if (code !in 0L..1023L) continue
        val r = table[code.toInt()]
        refSamples++
        if (r != 0) refNonzero++
        refMin = minOf(refMin, r)
        refMax = maxOf(refMax, r)
      }
    }
    fun compare(pts: Long, gpu: Int, ref: Int) {
      val t = byPts[pts] ?: return
      if (gpu !in 0..1023 || ref !in 0..1023) return
      gpuSamples++
      if (t[gpu] == t[ref]) gpuExact++
    }
    fun report(): String = "LUT fresh$fresh reuse$reused off$disabled miss$missing NZ$refNonzero/$refSamples range$refMin..$refMax GPUres$gpuExact/$gpuSamples"
  }

  // Compare timestamp-matched nearest-neighbour luma samples to an independently
  // software-decoded 10-bit reference. A nonzero lower bit alone is not proof.
  private class GpuComparison(private val refs: Map<Long, LongArray>, private val tables: ResidualTables) {
    var tested = 0
    var paired = 0
    var exact = 0
    var total = 0
    var lower = 0
    var err = 0L
    var err8 = 0L
    var problem = ""
    fun inspect(buffer: HardwareBuffer, pts: Long) {
      if (tested >= 4 || problem.isNotEmpty()) return
      val ref = refs[pts] ?: return
      tested++
      val gpu = try { FelGpuNative.sample(buffer) } catch (e: Throwable) {
        problem = e.javaClass.simpleName; return
      }
      if (gpu.size != 259 || gpu[0] != 0) { problem = gpu.joinToString(","); return }
      if (gpu[1] != 1920 || gpu[2] != 1080) { problem = "size ${gpu[1]}x${gpu[2]}"; return }
      fun error(flip: Boolean): Long {
        var e = 0L
        for (i in 0 until 256) {
          val j = if (flip) (15 - i / 16) * 16 + i % 16 else i
          e += kotlin.math.abs(gpu[i+3].toLong() - ref[j])
        }
        return e
      }
      val flip = error(true) < error(false)
      paired++
      for (i in 0 until 256) {
        val j = if (flip) (15 - i / 16) * 16 + i % 16 else i
        val v = gpu[i+3]
        val r = ref[j].toInt()
        if (v == r) exact++
        tables.compare(pts, v, r)
        if ((r and 3) != 0) lower++
        err += kotlin.math.abs(v - r)
        // Ideal 8-bit normalized round-trip baseline, not an assumption about vendor rounding.
        val q = (r * 255 + 511) / 1023
        val back = (q * 1023 + 127) / 255
        err8 += kotlin.math.abs(back - r)
        total++
      }
    }
    fun report(): String = "GPU refs${refs.size} tried$tested pairs$paired exact$exact/$total refLow$lower err$err vs8:$err8" +
      (if (problem.isNotEmpty()) " fail:$problem" else "")
  }

  // Separate, off-screen Surface probe. Never connects to the display or BL.
  // A HardwareBuffer format is allocation evidence only, not proof of exact samples.
  private fun surfaceProbe(name: String, aus: List<Au>, csd: ByteArray, request: Int, tables: ResidualTables): String {
    var reader: ImageReader? = null
    var decoder: MediaCodec? = null
    var received = 0
    var p010 = 0
    var low2 = 0
    var read = 0
    var matchedSurface = 0
    val formats = linkedSetOf<String>()
    val expected = HashMap<Long, Int>()
    val references = if (request == 34 && android.os.Build.VERSION.SDK_INT >= 28 && FelGpuNative.loaded) {
      try {
        val chunk = aus.take(32)
        val flat = FelGpuNative.reference(chunk.map { it.bytes }.toTypedArray(), chunk.map { it.pts }.toLongArray(), csd)
        (0 until flat.size / 257).associate { i ->
          val start = i * 257
          flat[start] to flat.copyOfRange(start + 1, start + 257)
        }
      } catch (_: Throwable) { emptyMap<Long, LongArray>() }
    } else emptyMap<Long, LongArray>()
    references.forEach { (pts, codes) -> tables.inspectReference(pts, codes) }
    val gpu = GpuComparison(references, tables)
    try {
      val r = ImageReader.newInstance(1920, 1080, request, 3)
      reader = r
      val f = MediaFormat.createVideoFormat("video/hevc", 1920, 1080)
      f.setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(csd))
      f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, aus.maxOf { it.bytes.size }.coerceAtLeast(256 * 1024))
      val c = MediaCodec.createByCodecName(name)
      decoder = c
      c.configure(f, r.surface, null, 0)
      c.start()
      val info = MediaCodec.BufferInfo()
      val limit = minOf(32, aus.size)
      val deadline = SystemClock.elapsedRealtime() + 2800
      var next = 0
      var queuedEos = false
      var outputEosAt = 0L
      fun drain() {
        while (true) {
          val img = r.acquireNextImage() ?: break
          try {
            received++
            val pts = img.timestamp / 1000
            val count = expected[pts] ?: 0
            if (count > 0) { matchedSurface++; expected[pts] = count - 1 }
            val hardware = if (android.os.Build.VERSION.SDK_INT >= 28) img.hardwareBuffer else null
            try {
              formats.add("i" + img.format.toString(16) + "/h" + (hardware?.format?.toString(16) ?: "?"))
              if (request == 34 && hardware != null && count > 0) gpu.inspect(hardware, pts)
            } finally { hardware?.close() }
            if (img.format == 54 && img.planes.isNotEmpty()) {
              val plane = img.planes[0]
              val b = plane.buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
              val rect = img.cropRect
              var samplesRead = 0
              if (plane.pixelStride >= 2 && rect.width() > 0 && rect.height() > 0) {
                for (gy in 0 until 8) for (gx in 0 until 8) {
                  val x = rect.left + gx * (rect.width() - 1) / 7
                  val y = rect.top + gy * (rect.height() - 1) / 7
                  val i = b.position().toLong() + y.toLong() * plane.rowStride + x.toLong() * plane.pixelStride
                  if (i < b.position() || i + 2 > b.limit()) continue
                  val v = (b.getShort(i.toInt()).toInt() and 65535) ushr 6
                  samplesRead++
                  if ((v and 3) != 0) low2++
                }
              }
              if (samplesRead > 0) { p010++; read += samplesRead }
            }
          } finally { img.close() }
        }
      }
      while (SystemClock.elapsedRealtime() < deadline) {
        drain()
        if (!queuedEos) {
          val i = c.dequeueInputBuffer(0)
          if (i >= 0) {
            if (next < limit) {
              val au = aus[next++]
              val b = c.getInputBuffer(i) ?: error("No surface input")
              b.clear()
              b.put(au.bytes)
              c.queueInputBuffer(i, 0, au.bytes.size, au.pts, 0)
            } else {
              c.queueInputBuffer(i, 0, 0, aus[limit - 1].pts + 1, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
              queuedEos = true
            }
          }
        }
        if (outputEosAt == 0L) {
          val out = c.dequeueOutputBuffer(info, 5000)
          if (out >= 0) {
            val render = info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
            if (render) {
              expected[info.presentationTimeUs] = (expected[info.presentationTimeUs] ?: 0) + 1
              c.releaseOutputBuffer(out, info.presentationTimeUs * 1000L)
            } else c.releaseOutputBuffer(out, false)
            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputEosAt = SystemClock.elapsedRealtime()
          }
        } else {
          if (SystemClock.elapsedRealtime() - outputEosAt > 200) break
          Thread.sleep(5)
        }
      }
      drain()
      return "S${request.toString(16)} ${formats.joinToString(",").ifEmpty { "-" }} n$received pts$matchedSurface p10:$p010 low:$low2/$read" + (if (request == 34) " | " + gpu.report() else "")
    } catch (e: Exception) {
      return "S${request.toString(16)} ${e.javaClass.simpleName} n$received"
    } finally {
      try { decoder?.release() } catch (_: Exception) {}
      try { reader?.close() } catch (_: Exception) {}
    }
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
      val source = sourceDepth(parameterSets[33])
      val tables = ResidualTables(aus)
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
      val colors = try {
        MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.first { it.name == name }
          .getCapabilitiesForType("video/hevc").colorFormats.toList()
      } catch (_: Exception) { emptyList<Int>() }
      val advertisesP010 = colors.contains(54)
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
      // Release the first decoder before opening a second instance; BL stays active.
      c.release()
      codec = null
      val surface = if (readback.tenBit == 0 && decoded > 0) {
        val p = surfaceProbe(name, aus, snapshot.second, 54, tables)
        // Opaque native surfaces may retain precision even if CPU P010 is unsupported.
        if (p.contains("p10:") && !p.contains("p10:0")) p
        else p + " | " + surfaceProbe(name, aus, snapshot.second, 34, tables)
      } else "surface skipped"
      status = "SPS $source bit | CF " + colors.joinToString(",") { it.toString(16) } +
        " | " + (if (decoded > 0) readback.report() else "No EL frames") + " | " + surface + " | " + tables.report()
    } catch (e: Exception) {
      status = "EL decoder failed: ${e.javaClass.simpleName}: ${e.message.orEmpty().take(100)}"
    } finally {
      try { codec?.release() } catch (_: Exception) {}
      synchronized(lock) { finished = true; samples.clear() }
    }
  }
}
