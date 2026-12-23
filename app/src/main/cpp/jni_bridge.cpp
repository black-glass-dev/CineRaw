// JNI entry points for com.cineraw.app.jni.NativeBridge.
//
// Static naming: Java_com_cineraw_app_jni_NativeBridge_<method>
// (kept alive by app/proguard-rules.pro).

#include <jni.h>
#include <android/bitmap.h>

#include <algorithm>
#include <cstdint>
#include <cstring>
#include <vector>

#include "focus_peaking.h"
#include "zebra.h"
#include "scopes.h"
#include "histogram.h"
#include "color_pipeline.h"
#include "pixel_order.h"
#include "raw_develop.h"
#include "raw_thumbnail.h"
#include "jpeg_encode.h"
#include "wb_kelvin.h"

namespace {


const uint8_t* DirectBytes(JNIEnv* env, jobject buffer) {
    if (buffer == nullptr) return nullptr;
    return static_cast<const uint8_t*>(env->GetDirectBufferAddress(buffer));
}

}  // namespace

// Shared bitmap access for the scope functions: RGBA_8888 only, lock/unlock around `fn`.
template <typename Fn>
void WithRgbaPixels(JNIEnv* env, jobject bitmap, int min_w, int min_h, Fn&& fn) {
    if (bitmap == nullptr) return;
    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return;
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return;
    if (static_cast<int>(info.width) < min_w || static_cast<int>(info.height) < min_h) return;
    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS ||
        pixels == nullptr) {
        return;
    }
    fn(static_cast<uint32_t*>(pixels), static_cast<int>(info.stride / 4),
       static_cast<int>(info.width), static_cast<int>(info.height));
    AndroidBitmap_unlockPixels(env, bitmap);
}

cineraw::YuvPlanes MakePlanes(const uint8_t* y, jint y_stride, const uint8_t* u, jint u_stride,
                              jint u_pixel, const uint8_t* v, jint v_stride, jint v_pixel,
                              jint width, jint height) {
    cineraw::YuvPlanes p;
    p.y = y;
    p.y_stride = y_stride;
    p.u = u;
    p.u_stride = u_stride;
    p.u_pixel = u_pixel;
    p.v = v;
    p.v_stride = v_stride;
    p.v_pixel = v_pixel;
    p.width = width;
    p.height = height;
    return p;
}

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

JNIEXPORT void JNICALL
Java_com_cineraw_app_jni_NativeBridge_computeWaveform(
    JNIEnv* env, jobject /* this */,
    jobject y_buf, jint y_row_stride,
    jobject u_buf, jint u_row_stride, jint u_pixel_stride,
    jobject v_buf, jint v_row_stride, jint v_pixel_stride,
    jint width, jint height, jboolean parade, jobject bitmap) {
    const uint8_t* y = DirectBytes(env, y_buf);
    const uint8_t* u = DirectBytes(env, u_buf);
    const uint8_t* v = DirectBytes(env, v_buf);
    if (y == nullptr || u == nullptr || v == nullptr || width <= 0 || height <= 0) return;
    const cineraw::YuvPlanes p = MakePlanes(y, y_row_stride, u, u_row_stride, u_pixel_stride,
                                            v, v_row_stride, v_pixel_stride, width, height);
    WithRgbaPixels(env, bitmap, 8, 8, [&](uint32_t* px, int stride, int w, int h) {
        cineraw::ComputeWaveform(p, parade == JNI_TRUE, px, w, h, stride);
    });
}

JNIEXPORT void JNICALL
Java_com_cineraw_app_jni_NativeBridge_computeVectorscope(
    JNIEnv* env, jobject /* this */,
    jobject y_buf, jint y_row_stride,
    jobject u_buf, jint u_row_stride, jint u_pixel_stride,
    jobject v_buf, jint v_row_stride, jint v_pixel_stride,
    jint width, jint height, jobject bitmap) {
    const uint8_t* y = DirectBytes(env, y_buf);
    const uint8_t* u = DirectBytes(env, u_buf);
    const uint8_t* v = DirectBytes(env, v_buf);
    if (y == nullptr || u == nullptr || v == nullptr || width <= 0 || height <= 0) return;
    const cineraw::YuvPlanes p = MakePlanes(y, y_row_stride, u, u_row_stride, u_pixel_stride,
                                            v, v_row_stride, v_pixel_stride, width, height);
    WithRgbaPixels(env, bitmap, 32, 32, [&](uint32_t* px, int stride, int w, int h) {
        // The scope is square: use the smaller side.
        cineraw::ComputeVectorscope(p, px, w < h ? w : h, stride);
    });
}

JNIEXPORT void JNICALL
Java_com_cineraw_app_jni_NativeBridge_computeFalseColor(
    JNIEnv* env, jobject /* this */,
    jobject y_buf, jint y_row_stride,
    jint width, jint height, jobject bitmap) {
    const uint8_t* y = DirectBytes(env, y_buf);
    if (y == nullptr || width <= 0 || height <= 0) return;
    WithRgbaPixels(env, bitmap, width, height, [&](uint32_t* px, int stride, int, int) {
        cineraw::ComputeFalseColor(y, y_row_stride, width, height, px, stride);
    });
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
    jboolean natural, jint look, jint look_percent, jobject bitmap) {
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
                                        width, height, cfa, black, white_level, cp,
                                        natural == JNI_TRUE, look, look_percent);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jbyteArray JNICALL
Java_com_cineraw_app_jni_NativeBridge_developJpeg(
    JNIEnv* env, jobject /* this */,
    jobject raw_buf, jint row_stride, jint pixel_stride,
    jint width, jint height, jint cfa,
    jintArray black_levels, jint white_level,
    jfloatArray gains, jfloatArray ccm,
    jint crop_x, jint crop_y, jint crop_w, jint crop_h,
    jint rotation, jint quality, jboolean natural, jint look, jint look_percent) {
    const uint8_t* raw = DirectBytes(env, raw_buf);
    if (raw == nullptr || black_levels == nullptr || gains == nullptr || ccm == nullptr) {
        return nullptr;
    }

    cineraw::DevelopParams p;
    p.raw = raw;
    p.row_stride = row_stride;
    p.pixel_stride = pixel_stride;
    p.width = width;
    p.height = height;
    p.cfa = cfa;
    jint black[4] = {0, 0, 0, 0};
    env->GetIntArrayRegion(black_levels, 0, 4, black);
    for (int i = 0; i < 4; ++i) p.black[i] = black[i];
    p.white = white_level;

    // Same gain and matrix convention as rawToBitmap: normalise green to 1.
    jfloat g[4] = {1.0f, 1.0f, 1.0f, 1.0f};
    env->GetFloatArrayRegion(gains, 0, 4, g);
    jfloat m[9] = {1.0f, 0.0f, 0.0f, 0.0f, 1.0f, 0.0f, 0.0f, 0.0f, 1.0f};
    env->GetFloatArrayRegion(ccm, 0, 9, m);
    const float green = std::max(0.0001f, 0.5f * (g[1] + g[2]));
    p.color.gain_r = g[0] / green;
    p.color.gain_g = 1.0f;
    p.color.gain_b = g[3] / green;
    for (int i = 0; i < 9; ++i) p.color.ccm[i] = m[i];

    p.crop_x = crop_x;
    p.crop_y = crop_y;
    p.crop_w = crop_w;
    p.crop_h = crop_h;
    p.rotation = rotation;
    p.natural = natural == JNI_TRUE;
    p.look = look;
    p.look_percent = look_percent;

    cineraw::YccImage image;
    if (!cineraw::DevelopUpright(p, image)) return nullptr;

    std::vector<uint8_t> jpeg;
    if (!cineraw::EncodeYcc444(image.data.data(), image.width, image.height, quality, jpeg)) {
        return nullptr;
    }
    jbyteArray result = env->NewByteArray(static_cast<jsize>(jpeg.size()));
    if (result == nullptr) return nullptr;
    env->SetByteArrayRegion(result, 0, static_cast<jsize>(jpeg.size()),
                            reinterpret_cast<const jbyte*>(jpeg.data()));
    return result;
}

}  // extern "C"
