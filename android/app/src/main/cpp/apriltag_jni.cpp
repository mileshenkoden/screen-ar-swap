#include <jni.h>
#include <cstdint>
#include <cstring>
#include <vector>
#include <algorithm>
#include <android/log.h>
#include "klt_tracker.h"

extern "C" {
#include "apriltag.h"
#include "tag25h9.h"
#include "common/image_u8.h"
#include "common/zarray.h"
}

namespace {
struct DetectorHandle {
    apriltag_family_t* tfRoi = nullptr;
    apriltag_detector_t* tdRoi = nullptr;

    apriltag_family_t* tfFull = nullptr;
    apriltag_detector_t* tdFull = nullptr;

    KltTracker klt;
    std::vector<uint8_t> halfY;
    int halfW = 0;
    int halfH = 0;

    std::vector<uint8_t> roiBuf;
    std::vector<uint8_t> packedBuf;
};

struct TagSlot {
    bool found = false;
    float margin = -1.0f;
    float corners[8] = {0};
};

inline void rotateNormCW(float u, float v, int rotationDeg, float& outU, float& outV) {
    int norm = ((rotationDeg % 360) + 360) % 360;
    switch (norm) {
        case 90:
            outU = 1.0f - v;
            outV = u;
            break;
        case 180:
            outU = 1.0f - u;
            outV = 1.0f - v;
            break;
        case 270:
            outU = v;
            outV = 1.0f - u;
            break;
        default:
            outU = u;
            outV = v;
            break;
    }
}

void collectDetections(
    zarray_t* detections,
    int x0,
    int y0,
    float invW,
    float invH,
    int rotationDeg,
    TagSlot best[4]
) {
    const int n = zarray_size(detections);
    for (int i = 0; i < n; ++i) {
        apriltag_detection_t* det = nullptr;
        zarray_get(detections, i, &det);
        if (!det) continue;
        if (det->id < 0 || det->id > 3) continue;
        if (det->hamming > 1) continue;
        const float minMargin = (det->hamming == 0) ? 12.0f : 20.0f;
        if (det->decision_margin < minMargin) continue;

        TagSlot& slot = best[det->id];
        if (!slot.found || det->decision_margin > slot.margin) {
            slot.found = true;
            slot.margin = det->decision_margin;
            for (int c = 0; c < 4; ++c) {
                float su = (static_cast<float>(det->p[c][0]) + static_cast<float>(x0)) * invW;
                float sv = (static_cast<float>(det->p[c][1]) + static_cast<float>(y0)) * invH;
                rotateNormCW(su, sv, rotationDeg, slot.corners[c * 2], slot.corners[c * 2 + 1]);
            }
        }
    }
}

void copyPlaneTight(
    const uint8_t* src,
    int rowStride,
    int pixelStride,
    int w,
    int h,
    uint8_t* dst
) {
    if (pixelStride == 1) {
        if (rowStride == w) {
            std::memcpy(dst, src, static_cast<size_t>(w) * h);
        } else {
            for (int y = 0; y < h; ++y) {
                std::memcpy(dst + static_cast<size_t>(y) * w,
                            src + static_cast<size_t>(y) * rowStride,
                            static_cast<size_t>(w));
            }
        }
    } else {
        for (int y = 0; y < h; ++y) {
            const uint8_t* row = src + static_cast<size_t>(y) * rowStride;
            uint8_t* outRow = dst + static_cast<size_t>(y) * w;
            for (int x = 0; x < w; ++x) {
                outRow[x] = row[static_cast<size_t>(x) * pixelStride];
            }
        }
    }
}

void copyPatch(
    const uint8_t* src,
    int rowStride,
    int pixelStride,
    int x0,
    int y0,
    int w,
    int h,
    std::vector<uint8_t>& outBuf
) {
    outBuf.resize(static_cast<size_t>(w) * h);
    uint8_t* dst = outBuf.data();
    if (pixelStride == 1) {
        for (int y = 0; y < h; ++y) {
            std::memcpy(dst + static_cast<size_t>(y) * w,
                        src + static_cast<size_t>(y0 + y) * rowStride + x0,
                        static_cast<size_t>(w));
        }
    } else {
        for (int y = 0; y < h; ++y) {
            const uint8_t* row = src + static_cast<size_t>(y0 + y) * rowStride + static_cast<size_t>(x0) * pixelStride;
            uint8_t* outRow = dst + static_cast<size_t>(y) * w;
            for (int x = 0; x < w; ++x) {
                outRow[x] = row[static_cast<size_t>(x) * pixelStride];
            }
        }
    }
}
} // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_screenar_app_tracking_AprilTagDetector_nativeCreate(JNIEnv*, jobject) {
    auto* handle = new DetectorHandle();

    handle->tfRoi = tag25h9_create();
    handle->tdRoi = apriltag_detector_create();
    apriltag_detector_add_family_bits(handle->tdRoi, handle->tfRoi, 1);
    handle->tdRoi->quad_decimate = 1.0f;
    handle->tdRoi->quad_sigma = 0.0f;
    handle->tdRoi->nthreads = 1;
    handle->tdRoi->debug = 0;
    handle->tdRoi->refine_edges = 1;

    handle->tfFull = tag25h9_create();
    handle->tdFull = apriltag_detector_create();
    apriltag_detector_add_family_bits(handle->tdFull, handle->tfFull, 1);
    handle->tdFull->quad_decimate = 1.5f;
    handle->tdFull->quad_sigma = 0.0f;
    handle->tdFull->nthreads = 4;
    handle->tdFull->debug = 0;
    handle->tdFull->refine_edges = 1;

    return reinterpret_cast<jlong>(handle);
}

extern "C" JNIEXPORT void JNICALL
Java_com_screenar_app_tracking_AprilTagDetector_nativeDestroy(JNIEnv*, jobject, jlong ptr) {
    auto* handle = reinterpret_cast<DetectorHandle*>(ptr);
    if (!handle) return;
    if (handle->tdRoi) apriltag_detector_destroy(handle->tdRoi);
    if (handle->tfRoi) tag25h9_destroy(handle->tfRoi);
    if (handle->tdFull) apriltag_detector_destroy(handle->tdFull);
    if (handle->tfFull) tag25h9_destroy(handle->tfFull);
    delete handle;
}

/**
 * Packs CameraX YUV_420_888 planes into tight contiguous GL upload buffers (yOut: WxH,
 * uOut/vOut: (W/2)x(H/2)) AND generates the 2x-downsampled grayscale buffer (`halfY`) for
 * fast 1.5-3.0 ms pyramidal KLT optical flow — all in ~0.5 ms.
 */
extern "C" JNIEXPORT jboolean JNICALL
Java_com_screenar_app_tracking_AprilTagDetector_nativePackYuv(
    JNIEnv* env,
    jobject,
    jlong ptr,
    jobject yIn, jint yOff, jint yRowStride, jint yPixStride,
    jobject uIn, jint uOff, jint uRowStride, jint uPixStride,
    jobject vIn, jint vOff, jint vRowStride, jint vPixStride,
    jint width, jint height,
    jobject yOut, jobject uOut, jobject vOut
) {
    auto* handle = reinterpret_cast<DetectorHandle*>(ptr);
    if (!handle || width < 4 || height < 4) return JNI_FALSE;

    auto* ySrcBase = static_cast<uint8_t*>(env->GetDirectBufferAddress(yIn));
    auto* uSrcBase = static_cast<uint8_t*>(env->GetDirectBufferAddress(uIn));
    auto* vSrcBase = static_cast<uint8_t*>(env->GetDirectBufferAddress(vIn));
    auto* yDst = static_cast<uint8_t*>(env->GetDirectBufferAddress(yOut));
    auto* uDst = static_cast<uint8_t*>(env->GetDirectBufferAddress(uOut));
    auto* vDst = static_cast<uint8_t*>(env->GetDirectBufferAddress(vOut));
    if (!ySrcBase || !uSrcBase || !vSrcBase || !yDst || !uDst || !vDst) return JNI_FALSE;

    const int cw = width / 2;
    const int ch = height / 2;
    if (env->GetDirectBufferCapacity(yOut) < static_cast<jlong>(width) * height ||
        env->GetDirectBufferCapacity(uOut) < static_cast<jlong>(cw) * ch ||
        env->GetDirectBufferCapacity(vOut) < static_cast<jlong>(cw) * ch) {
        return JNI_FALSE;
    }

    copyPlaneTight(ySrcBase + yOff, yRowStride, yPixStride, width, height, yDst);
    copyPlaneTight(uSrcBase + uOff, uRowStride, uPixStride, cw, ch, uDst);
    copyPlaneTight(vSrcBase + vOff, vRowStride, vPixStride, cw, ch, vDst);

    // 2x2 box downsample Y -> halfY for pyramidal KLT optical flow
    handle->halfW = cw;
    handle->halfH = ch;
    handle->halfY.resize(static_cast<size_t>(cw) * ch);
    uint8_t* hDst = handle->halfY.data();
    for (int y = 0; y < ch; ++y) {
        const uint8_t* r0 = yDst + static_cast<size_t>(2 * y) * width;
        const uint8_t* r1 = r0 + width;
        uint8_t* out = hDst + static_cast<size_t>(y) * cw;
        for (int x = 0; x < cw; ++x) {
            int x2 = x * 2;
            out[x] = static_cast<uint8_t>((r0[x2] + r0[x2 + 1] + r1[x2] + r1[x2 + 1] + 2) >> 2);
        }
    }
    return JNI_TRUE;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_screenar_app_tracking_AprilTagDetector_nativeSeedKlt(
    JNIEnv*,
    jobject,
    jlong ptr,
    jint x0Full,
    jint y0Full,
    jint x1Full,
    jint y1Full
) {
    auto* handle = reinterpret_cast<DetectorHandle*>(ptr);
    if (!handle || handle->halfY.empty() || handle->halfW < 32 || handle->halfH < 32) return 0;
    return handle->klt.seedFeatures(
        handle->halfY.data(), handle->halfW, handle->halfH,
        x0Full / 2, y0Full / 2, x1Full / 2, y1Full / 2
    );
}

extern "C" JNIEXPORT void JNICALL
Java_com_screenar_app_tracking_AprilTagDetector_nativeResetKlt(JNIEnv*, jobject, jlong ptr) {
    auto* handle = reinterpret_cast<DetectorHandle*>(ptr);
    if (handle) handle->klt.reset();
}

/**
 * Tracks KLT points into the latest `halfY` frame (built by `nativePackYuv`).
 * Returns packed float array: 4 floats per surviving point `[prevU, prevV, currU, currV]`
 * in upright normalized [0..1]^2 coordinates.
 */
extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_screenar_app_tracking_AprilTagDetector_nativeTrackKlt(
    JNIEnv* env,
    jobject,
    jlong ptr,
    jint rotationDeg
) {
    auto* handle = reinterpret_cast<DetectorHandle*>(ptr);
    if (!handle || handle->halfY.empty() || !handle->klt.hasActiveFeatures()) {
        return env->NewFloatArray(0);
    }

    float prevPts[KltTracker::MAX_PTS * 2];
    float currPts[KltTracker::MAX_PTS * 2];
    int tracked = handle->klt.trackFrame(
        handle->halfY.data(), handle->halfW, handle->halfH,
        prevPts, currPts, KltTracker::MAX_PTS
    );
    if (tracked <= 0) {
        return env->NewFloatArray(0);
    }

    const float invW = 1.0f / static_cast<float>(handle->halfW);
    const float invH = 1.0f / static_cast<float>(handle->halfH);
    std::vector<float> out(static_cast<size_t>(tracked) * 4);
    for (int i = 0; i < tracked; ++i) {
        float pu, pv, cu, cv;
        rotateNormCW(prevPts[i * 2] * invW, prevPts[i * 2 + 1] * invH, rotationDeg, pu, pv);
        rotateNormCW(currPts[i * 2] * invW, currPts[i * 2 + 1] * invH, rotationDeg, cu, cv);
        out[i * 4 + 0] = pu;
        out[i * 4 + 1] = pv;
        out[i * 4 + 2] = cu;
        out[i * 4 + 3] = cv;
    }

    jfloatArray res = env->NewFloatArray(static_cast<jsize>(out.size()));
    env->SetFloatArrayRegion(res, 0, static_cast<jsize>(out.size()), out.data());
    return res;
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_screenar_app_tracking_AprilTagDetector_nativeDetect(
    JNIEnv* env,
    jobject,
    jlong ptr,
    jobject yByteBuffer,
    jint bufOffset,
    jint width,
    jint height,
    jint rowStride,
    jint pixelStride,
    jint rotationDeg,
    jintArray roiRects
) {
    auto* handle = reinterpret_cast<DetectorHandle*>(ptr);
    if (!handle || !handle->tdFull || !yByteBuffer || width <= 0 || height <= 0 || rowStride <= 0 || pixelStride <= 0) {
        return env->NewFloatArray(0);
    }

    auto* basePtr = static_cast<uint8_t*>(env->GetDirectBufferAddress(yByteBuffer));
    const jlong cap = env->GetDirectBufferCapacity(yByteBuffer);
    if (!basePtr || cap <= 0 || bufOffset < 0) {
        return env->NewFloatArray(0);
    }

    const int64_t requiredBytes =
        static_cast<int64_t>(bufOffset) +
        static_cast<int64_t>(height - 1) * rowStride +
        static_cast<int64_t>(width - 1) * pixelStride + 1;
    if (requiredBytes > cap) {
        return env->NewFloatArray(0);
    }

    const uint8_t* src = basePtr + bufOffset;
    const float invW = 1.0f / static_cast<float>(width);
    const float invH = 1.0f / static_cast<float>(height);
    TagSlot best[4];

    int foundCount = 0;
    if (roiRects != nullptr) {
        const jsize len = env->GetArrayLength(roiRects);
        if (len >= 4) {
            jint* rects = env->GetIntArrayElements(roiRects, nullptr);
            if (rects != nullptr) {
                for (jsize i = 0; i + 3 < len; i += 4) {
                    int x0 = std::max(0, std::min(static_cast<int>(rects[i]), width - 1));
                    int y0 = std::max(0, std::min(static_cast<int>(rects[i + 1]), height - 1));
                    int rw = std::min(static_cast<int>(rects[i + 2]), width - x0);
                    int rh = std::min(static_cast<int>(rects[i + 3]), height - y0);
                    if (rw < 32 || rh < 32) continue;

                    copyPatch(src, rowStride, pixelStride, x0, y0, rw, rh, handle->roiBuf);
                    image_u8_t roiIm = { rw, rh, rw, handle->roiBuf.data() };
                    zarray_t* dets = apriltag_detector_detect(handle->tdRoi, &roiIm);
                    collectDetections(dets, x0, y0, invW, invH, rotationDeg, best);
                    apriltag_detections_destroy(dets);
                }
                env->ReleaseIntArrayElements(roiRects, rects, JNI_ABORT);
            }
        }
        for (int id = 0; id < 4; ++id) {
            if (best[id].found) foundCount++;
        }
    }

    if (foundCount < 2) {
        uint8_t* fullPtr = const_cast<uint8_t*>(src);
        int32_t fullStride = width;
        if (rowStride != width || pixelStride != 1 || bufOffset != 0) {
            copyPatch(src, rowStride, pixelStride, 0, 0, width, height, handle->packedBuf);
            fullPtr = handle->packedBuf.data();
        }
        image_u8_t fullIm = { width, height, fullStride, fullPtr };
        zarray_t* dets = apriltag_detector_detect(handle->tdFull, &fullIm);
        collectDetections(dets, 0, 0, invW, invH, rotationDeg, best);
        apriltag_detections_destroy(dets);
    }

    std::vector<float> out;
    out.reserve(40);
    for (int id = 0; id < 4; ++id) {
        if (!best[id].found) continue;
        out.push_back(static_cast<float>(id));
        for (int k = 0; k < 8; ++k) {
            out.push_back(best[id].corners[k]);
        }
        out.push_back(best[id].margin);
    }

    jfloatArray result = env->NewFloatArray(static_cast<jsize>(out.size()));
    if (!out.empty()) {
        env->SetFloatArrayRegion(result, 0, static_cast<jsize>(out.size()), out.data());
    }
    return result;
}
