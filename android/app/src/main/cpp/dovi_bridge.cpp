#include <android/log.h>
#include <jni.h>

#include <cstring>
#include <memory>
#include <new>
#include <vector>

#define TAG "DoviBridge"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)

#if DOVI_REAL_LINKED
#include "include/libdovi/rpu_parser.h"
#endif

static const char* BRIDGE_VERSION = "1.0.0";
static constexpr jint CONVERT_FAILED = -1;
static constexpr jint DESTINATION_TOO_SMALL = -2;
static constexpr jint MAX_RPU_INPUT_SIZE = 8192;
static constexpr size_t MAX_RPU_OUTPUT_SIZE = 16384;
static constexpr int MAX_ERROR_LOG_LENGTH = 256;

extern "C" JNIEXPORT jint JNICALL Java_com_edde746_plezy_exoplayer_DoviBridge_nativeConvertDv7RpuToDv81(
    JNIEnv* env, jclass, jbyteArray payload, jint payload_offset, jint payload_length, jbyteArray output,
    jint output_offset, jint output_capacity, jint mode) {
#if !DOVI_REAL_LINKED
  return CONVERT_FAILED;
#else
  if (payload == nullptr || output == nullptr) return CONVERT_FAILED;
  if (payload_offset < 0 || payload_length <= 0 || output_offset < 0 || output_capacity < 0) {
    return CONVERT_FAILED;
  }

  const jsize payload_array_len = env->GetArrayLength(payload);
  const jsize output_array_len = env->GetArrayLength(output);
  if (payload_offset > payload_array_len || payload_length > payload_array_len - payload_offset) {
    return CONVERT_FAILED;
  }
  if (output_offset > output_array_len) return DESTINATION_TOO_SMALL;

  const jsize logical_output_len = output_capacity < output_array_len ? output_capacity : output_array_len;
  if (output_offset > logical_output_len) return DESTINATION_TOO_SMALL;

  // Valid RPU NALs are typically <2 KiB; reject unreasonable sizes
  if (payload_length > MAX_RPU_INPUT_SIZE) {
    LOGW("RPU payload too large (%d bytes), skipping", payload_length);
    return CONVERT_FAILED;
  }

  // Copy to native heap so libdovi never touches JVM heap memory.
  // Do not use GetPrimitiveArrayCritical here: it can block concurrent GC
  // compaction during sustained playback. A thread-local scratch buffer avoids
  // per-frame heap churn while keeping libdovi away from JVM heap memory.
  thread_local std::vector<uint8_t> scratch;
  try {
    scratch.resize(static_cast<size_t>(payload_length));
  } catch (...) {
    return CONVERT_FAILED;
  }

  env->GetByteArrayRegion(payload, payload_offset, payload_length, reinterpret_cast<jbyte*>(scratch.data()));
  if (env->ExceptionCheck()) {
    return CONVERT_FAILED;
  }

  // The input is a complete (possibly escaped) HEVC UNSPEC62 NAL. Parsing it as
  // a raw RPU after a framed-parser error can reinterpret malformed/truncated
  // NAL bytes as valid metadata.
  const auto rpu_len = static_cast<size_t>(payload_length);
  using RpuPtr = std::unique_ptr<DoviRpuOpaque, decltype(&dovi_rpu_free)>;
  RpuPtr rpu(dovi_parse_unspec62_nalu(scratch.data(), rpu_len), dovi_rpu_free);

  if (rpu == nullptr) {
    return CONVERT_FAILED;
  }

  const char* err = dovi_rpu_get_error(rpu.get());
  if (err != nullptr) {
    LOGW("RPU NAL parse failed: %.*s", MAX_ERROR_LOG_LENGTH, err);
    return CONVERT_FAILED;
  }

  // Mode 2 matches Kodi's P8.1 compatibility path and sets luma/chroma curves to no-op.
  int32_t ret = dovi_convert_rpu_with_mode(rpu.get(), static_cast<uint8_t>(mode));
  if (ret != 0) {
    err = dovi_rpu_get_error(rpu.get());
    LOGW("RPU conversion failed (mode %d): %.*s", mode, MAX_ERROR_LOG_LENGTH, err ? err : "unknown");
    return CONVERT_FAILED;
  }

  // Write back as UNSPEC62 NAL
  using DoviDataPtr = std::unique_ptr<const DoviData, decltype(&dovi_data_free)>;
  DoviDataPtr out(dovi_write_unspec62_nalu(rpu.get()), dovi_data_free);
  if (out == nullptr || out->data == nullptr || out->len == 0) {
    err = dovi_rpu_get_error(rpu.get());
    LOGW("RPU write failed: %.*s", MAX_ERROR_LOG_LENGTH, err ? err : "unknown");
    return CONVERT_FAILED;
  }

  if (out->len > MAX_RPU_OUTPUT_SIZE) {
    LOGW("RPU output unexpectedly large (%zu bytes), discarding", out->len);
    return CONVERT_FAILED;
  }

  const auto writable = static_cast<size_t>(logical_output_len - output_offset);
  if (out->len > writable) {
    return DESTINATION_TOO_SMALL;
  }

  env->SetByteArrayRegion(
      output, output_offset, static_cast<jsize>(out->len), reinterpret_cast<const jbyte*>(out->data));
  const bool write_failed = env->ExceptionCheck();
  const auto written = static_cast<jint>(out->len);

  return write_failed ? CONVERT_FAILED : written;
#endif
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_edde746_plezy_exoplayer_DoviBridge_nativeIsConversionPathReady(JNIEnv*, jclass) {
#if DOVI_REAL_LINKED
  return JNI_TRUE;
#else
  return JNI_FALSE;
#endif
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_edde746_plezy_exoplayer_DoviBridge_nativeGetBridgeVersion(JNIEnv* env, jclass) {
  return env->NewStringUTF(BRIDGE_VERSION);
}


// FEL Lite: original P7 RPU -> signed 16-bit-domain residual LUT.
// Result: [status, mapping_id, 3 x 1024 entries]; status 1 = fresh mapping,
// 2 = reference to previous mapping, 3 = residual disabled. No approximation
// is accepted for other quantizers, partition layouts or coefficient types.
extern "C" JNIEXPORT jintArray JNICALL
Java_com_edde746_plezy_exoplayer_FelLiteNative_lut(JNIEnv* env, jobject, jbyteArray nal) {
#if !DOVI_REAL_LINKED
  return nullptr;
#else
  if (!nal) return nullptr;
  const auto len = env->GetArrayLength(nal);
  if (len < 3 || len > MAX_RPU_INPUT_SIZE) return nullptr;
  std::vector<uint8_t> data(len);
  env->GetByteArrayRegion(nal, 0, len, reinterpret_cast<jbyte*>(data.data()));
  if (env->ExceptionCheck()) return nullptr;
  using Rpu = std::unique_ptr<DoviRpuOpaque, decltype(&dovi_rpu_free)>;
  Rpu rpu(dovi_parse_unspec62_nalu(data.data(), data.size()), dovi_rpu_free);
  if (!rpu || dovi_rpu_get_error(rpu.get())) return nullptr;
  using Header = std::unique_ptr<const DoviRpuDataHeader, decltype(&dovi_rpu_free_header)>;
  Header h(dovi_rpu_get_header(rpu.get()), dovi_rpu_free_header);
  if (!h || h->guessed_profile != 7) return nullptr;
  auto shortResult = [&](jint status, jint id) {
    jint values[2] = {status, id};
    jintArray out = env->NewIntArray(2);
    if (out) env->SetIntArrayRegion(out, 0, 2, values);
    return out;
  };
  if (h->disable_residual_flag) return shortResult(3, 0);
  if (h->use_prev_vdr_rpu_flag) {
    if (h->prev_vdr_rpu_id > 255) return nullptr;
    return shortResult(2, static_cast<jint>(h->prev_vdr_rpu_id));
  }
  using Mapping = std::unique_ptr<const DoviRpuDataMapping, decltype(&dovi_rpu_free_data_mapping)>;
  Mapping m(dovi_rpu_get_data_mapping(rpu.get()), dovi_rpu_free_data_mapping);
  if (!m || !m->nlq || m->nlq_method_idc != 0 || h->el_bit_depth_minus8 != 2 ||
      h->coefficient_data_type != 0 || h->coefficient_log2_denom < 15 ||
      h->coefficient_log2_denom > 48 || m->vdr_rpu_id > 255 ||
      m->num_x_partitions_minus1 != 0 || m->num_y_partitions_minus1 != 0) return nullptr;
  const unsigned denom = static_cast<unsigned>(h->coefficient_log2_denom);
  using Wide = __int128;
  const Wide scale = Wide(1) << denom;
  const Wide shift = Wide(1) << (denom - 15);
  const auto& n = *m->nlq;
  std::vector<jint> out(2 + 3 * 1024);
  out[0] = 1;
  out[1] = static_cast<jint>(m->vdr_rpu_id);
  for (int c = 0; c < 3; ++c) {
    if (n.nlq_offset[c] > 1023 || n.vdr_in_max_int[c] > 1 ||
        n.linear_deadzone_slope_int[c] > 1 || n.linear_deadzone_threshold_int[c] > 1 ||
        Wide(n.vdr_in_max[c]) >= scale || Wide(n.linear_deadzone_slope[c]) >= scale ||
        Wide(n.linear_deadzone_threshold[c]) >= scale) return nullptr;
    const Wide slope = Wide(n.linear_deadzone_slope_int[c]) * scale + n.linear_deadzone_slope[c];
    const Wide threshold = Wide(n.linear_deadzone_threshold_int[c]) * scale + n.linear_deadzone_threshold[c];
    const Wide bound = 2 * (Wide(n.vdr_in_max_int[c]) * scale + n.vdr_in_max[c]);
    for (int code = 0; code < 1024; ++code) {
      const int delta = code - n.nlq_offset[c];
      Wide q = 0;
      if (delta != 0) {
        const int sign = delta < 0 ? -1 : 1;
        q = Wide(2 * delta - sign) * slope + 2 * threshold * sign;
        if (q > bound) q = bound;
        if (q < -bound) q = -bound;
      }
      // Explicit floor division preserves the signed arithmetic-shift semantics.
      Wide v = q >= 0 ? q / shift : -((-q + shift - 1) / shift);
      if (v < -65536 || v > 65535) return nullptr;
      out[2 + 1024 * c + code] = static_cast<jint>(v);
    }
  }
  jintArray result = env->NewIntArray(out.size());
  if (result) env->SetIntArrayRegion(result, 0, out.size(), out.data());
  return result;
#endif
}
