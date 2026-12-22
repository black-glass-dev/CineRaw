// JNI entry points for com.cineraw.app.jni.NativeBridge.
//
// Static naming: Java_com_cineraw_app_jni_NativeBridge_<method>
// (kept alive by app/proguard-rules.pro).

#include <jni.h>
#include <android/bitmap.h>

#include <cstdint>
#include <cstring>
#include <vector>

#include "focus_peaking.h"
#include "histogram.h"
#include "raw_thumbnail.h"
#include "wb_kelvin.h"

namespace {

// Focus peaking overlay colour, amber #FFD54F, packed for an RGBA_8888 bitmap.
// Android bitmaps are RGBA in memory, so on little-endian the 32-bit word is
// 0xAABBGGRR. The previous 0xAARRGGBB value rendered as light blue.
constexpr uint32_t kPeakingColor = 0xFF4FD5FFu;

const uint8_t* DirectBytes(JNIEnv* env, jobject buffer) {
    if (buffer == nullptr) return nullptr;
    return static_cast<const uint8_t*>(env->GetDirectBufferAddress(buffer));
}

}  // namespace

extern "C" {

JNIEXPORT jintArray JNICALL
Java_com_cineraw_app_jni_NativeBridge_computeHistogram(
    JNIEnv* env, jobject /* this */,
    jobject y_buf, jint y_row_stride,
    jobject u_buf, jint u_row_stride, jint u_pixel_stride,
    jobject v_buf, jint v_row_stride, jint v_pixel_stride,
    jint width, jint height) {
    std::vector<int32_t> hist(1024, 0);

    const uint8_t* y = DirectBytes(env, y_buf);
    const uint8_t* u = DirectBytes(env, u_buf);
    const uint8_t* v = DirectBytes(env, v_buf);
    if (y != nullptr && u != nullptr && v != nullptr && width > 0 && height > 0) {
        cineraw::ComputeHistogram(y, y_row_stride,
                                  u, u_row_stride, u_pixel_stride,
                                  v, v_row_stride, v_pixel_stride,
                                  width, height, hist.data());
    }

    jintArray result = env->NewIntArray(1024);
    if (result == nullptr) return nullptr;
    env->SetIntArrayRegion(result, 0, 1024, hist.data());
    return result;
}

JNIEXPORT void JNICALL
Java_com_cineraw_app_jni_NativeBridge_computeFocusPeaking(
    JNIEnv* env, jobject /* this */,
    jobject y_buf, jint y_row_stride,
    jint width, jint height, jint threshold,
    jobject bitmap) {
    if (bitmap == nullptr || width <= 0 || height <= 0) return;

    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return;
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return;
    if (static_cast<int>(info.width) < width || static_cast<int>(info.height) < height) return;

    const uint8_t* y = DirectBytes(env, y_buf);
    if (y == nullptr) return;

    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS ||
        pixels == nullptr) {
        return;
    }

    const int out_stride = static_cast<int>(info.stride / 4);
    cineraw::ComputeFocusPeaking(y, y_row_stride, width, height, threshold,
                                 kPeakingColor,
                                 static_cast<uint32_t*>(pixels), out_stride);

    AndroidBitmap_unlockPixels(env, bitmap);
}

JNIEXPORT jfloatArray JNICALL
Java_com_cineraw_app_jni_NativeBridge_kelvinToGains(
    JNIEnv* env, jobject /* this */, jfloat kelvin) {
    float gains[4] = {1.0f, 1.0f, 1.0f, 1.0f};
    cineraw::KelvinToGains(kelvin, gains);

    jfloatArray result = env->NewFloatArray(4);
    if (result == nullptr) return nullptr;
    env->SetFloatArrayRegion(result, 0, 4, gains);
    return result;
}

JNIEXPORT jboolean JNICALL
Java_com_cineraw_app_jni_NativeBridge_rawToBitmap(
    JNIEnv* env, jobject /* this */,
    jobject raw_buf, jint row_stride, jint pixel_stride,
    jint width, jint height, jint cfa,
    jintArray black_levels, jint white_level,
    jobject bitmap) {
    const uint8_t* raw = DirectBytes(env, raw_buf);
    if (raw == nullptr || black_levels == nullptr) return JNI_FALSE;

    jint black[4] = {0, 0, 0, 0};
    env->GetIntArrayRegion(black_levels, 0, 4, black);

    const bool ok = cineraw::RawToBitmap(env, bitmap, raw, row_stride, pixel_stride,
                                        width, height, cfa, black, white_level);
    return ok ? JNI_TRUE : JNI_FALSE;
}

}  // extern "C"
