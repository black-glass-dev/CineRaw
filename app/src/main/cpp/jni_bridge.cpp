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
#include "zebra.h"
#include "histogram.h"
#include "color_pipeline.h"
#include "pixel_order.h"
#include "raw_thumbnail.h"
#include "wb_kelvin.h"

namespace {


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
    std::vector<int32_t> hist(cineraw::kHistogramSize, 0);

    const uint8_t* y = DirectBytes(env, y_buf);
    const uint8_t* u = DirectBytes(env, u_buf);
    const uint8_t* v = DirectBytes(env, v_buf);
    if (y != nullptr && u != nullptr && v != nullptr && width > 0 && height > 0) {
        cineraw::ComputeHistogram(y, y_row_stride,
                                  u, u_row_stride, u_pixel_stride,
                                  v, v_row_stride, v_pixel_stride,
                                  width, height, hist.data());
    }

    jintArray result = env->NewIntArray(cineraw::kHistogramSize);
    if (result == nullptr) return nullptr;
    env->SetIntArrayRegion(result, 0, cineraw::kHistogramSize, hist.data());
    return result;
}

JNIEXPORT void JNICALL
Java_com_cineraw_app_jni_NativeBridge_computeFocusPeaking(
    JNIEnv* env, jobject /* this */,
    jobject y_buf, jint y_row_stride,
    jint width, jint height, jint keep_permille,
    jint argb_color,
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
    cineraw::ComputeFocusPeaking(y, y_row_stride, width, height, keep_permille,
                                 cineraw::ArgbToBitmapPixel(static_cast<uint32_t>(argb_color)),
                                 static_cast<uint32_t*>(pixels), out_stride);

    AndroidBitmap_unlockPixels(env, bitmap);
}

JNIEXPORT void JNICALL
Java_com_cineraw_app_jni_NativeBridge_computeZebra(
    JNIEnv* env, jobject /* this */,
    jobject y_buf, jint y_row_stride,
    jint width, jint height, jint threshold,
    jint argb_color,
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
    cineraw::ComputeZebra(y, y_row_stride, width, height, threshold,
                          cineraw::ArgbToBitmapPixel(static_cast<uint32_t>(argb_color)),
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
    jfloatArray gains, jfloatArray ccm,
    jobject bitmap) {
    const uint8_t* raw = DirectBytes(env, raw_buf);
    if (raw == nullptr || black_levels == nullptr || gains == nullptr || ccm == nullptr) {
        return JNI_FALSE;
    }

    jint black[4] = {0, 0, 0, 0};
    env->GetIntArrayRegion(black_levels, 0, 4, black);

    // gains: R, Gb, Gr, B from COLOR_CORRECTION_GAINS. Normalise to green = 1 so
    // brightness is unchanged and only the colour balance moves.
    jfloat g[4] = {1.0f, 1.0f, 1.0f, 1.0f};
    env->GetFloatArrayRegion(gains, 0, 4, g);
    jfloat m[9] = {1.0f, 0.0f, 0.0f, 0.0f, 1.0f, 0.0f, 0.0f, 0.0f, 1.0f};
    env->GetFloatArrayRegion(ccm, 0, 9, m);

    cineraw::ColorPipeline cp;
    const float green = std::max(0.0001f, 0.5f * (g[1] + g[2]));
    cp.gain_r = g[0] / green;
    cp.gain_g = 1.0f;
    cp.gain_b = g[3] / green;
    for (int i = 0; i < 9; ++i) cp.ccm[i] = m[i];

    const bool ok = cineraw::RawToBitmap(env, bitmap, raw, row_stride, pixel_stride,
                                        width, height, cfa, black, white_level, cp);
    return ok ? JNI_TRUE : JNI_FALSE;
}

}  // extern "C"
