#include "klt_tracker.h"
#include <algorithm>
#include <cmath>
#include <cstring>

namespace {
inline float sampleBilinear(const uint8_t* img, int w, int h, float x, float y) {
    int ix = static_cast<int>(std::floor(x));
    int iy = static_cast<int>(std::floor(y));
    float fx = x - ix;
    float fy = y - iy;
    if (ix < 0) { ix = 0; fx = 0.0f; }
    if (iy < 0) { iy = 0; fy = 0.0f; }
    if (ix >= w - 1) { ix = w - 2; fx = 1.0f; }
    if (iy >= h - 1) { iy = h - 2; fy = 1.0f; }

    const uint8_t* r0 = img + iy * w + ix;
    const uint8_t* r1 = r0 + w;
    float top = r0[0] + fx * (r0[1] - r0[0]);
    float bot = r1[0] + fx * (r1[1] - r1[0]);
    return top + fy * (bot - top);
}

void downsample2x(const uint8_t* src, int sw, int sh, std::vector<uint8_t>& dst, int& dw, int& dh) {
    dw = std::max(1, sw / 2);
    dh = std::max(1, sh / 2);
    dst.resize(static_cast<size_t>(dw) * dh);
    uint8_t* out = dst.data();
    for (int y = 0; y < dh; ++y) {
        const uint8_t* r0 = src + (2 * y) * sw;
        const uint8_t* r1 = r0 + sw;
        uint8_t* o = out + y * dw;
        for (int x = 0; x < dw; ++x) {
            int x2 = 2 * x;
            int sum = r0[x2] + r0[x2 + 1] + r1[x2] + r1[x2 + 1];
            o[x] = static_cast<uint8_t>((sum + 2) >> 2);
        }
    }
}
} // namespace

void KltTracker::reset() {
    activeCount_ = 0;
}

void KltTracker::buildPyramid(const uint8_t* gray, int w, int h, Pyramid& pyr) {
    pyr.w[0] = w;
    pyr.h[0] = h;
    pyr.img[0].resize(static_cast<size_t>(w) * h);
    std::memcpy(pyr.img[0].data(), gray, static_cast<size_t>(w) * h);
    for (int lvl = 1; lvl < PYR_LEVELS; ++lvl) {
        downsample2x(pyr.img[lvl - 1].data(), pyr.w[lvl - 1], pyr.h[lvl - 1],
                     pyr.img[lvl], pyr.w[lvl], pyr.h[lvl]);
    }
}

int KltTracker::seedFeatures(const uint8_t* gray, int w, int h, int x0, int y0, int x1, int y1) {
    if (!gray || w < 32 || h < 32) {
        activeCount_ = 0;
        return 0;
    }
    buildPyramid(gray, w, h, pyrPrev_);

    const int margin = 12;
    int bx0 = std::max(margin, x0);
    int by0 = std::max(margin, y0);
    int bx1 = std::min(w - margin - 1, x1);
    int by1 = std::min(h - margin - 1, y1);
    if (bx1 - bx0 < 24 || by1 - by0 < 24) {
        bx0 = margin; by0 = margin;
        bx1 = w - margin - 1; by1 = h - margin - 1;
    }

    // 8 x 8 spatial grid bucketing -> evenly distributed strong Shi-Tomasi corners (max 64)
    constexpr int GX = 8;
    constexpr int GY = 8;
    float cellW = static_cast<float>(bx1 - bx0) / GX;
    float cellH = static_cast<float>(by1 - by0) / GY;

    activeCount_ = 0;
    const uint8_t* img = pyrPrev_.img[0].data();

    for (int gy = 0; gy < GY && activeCount_ < MAX_PTS; ++gy) {
        int cy0 = std::max(margin, static_cast<int>(by0 + gy * cellH));
        int cy1 = std::min(h - margin - 1, static_cast<int>(by0 + (gy + 1) * cellH));
        for (int gx = 0; gx < GX && activeCount_ < MAX_PTS; ++gx) {
            int cx0 = std::max(margin, static_cast<int>(bx0 + gx * cellW));
            int cx1 = std::min(w - margin - 1, static_cast<int>(bx0 + (gx + 1) * cellW));

            float bestScore = 1800.0f; // Minimum Shi-Tomasi lambda_min threshold
            int bestX = -1, bestY = -1;

            // Stride-2 scan inside each cell for blazing speed
            for (int y = cy0; y < cy1; y += 2) {
                for (int x = cx0; x < cx1; x += 2) {
                    float sxx = 0.0f, syy = 0.0f, sxy = 0.0f;
                    for (int dy = -2; dy <= 2; ++dy) {
                        const uint8_t* rM = img + (y + dy - 1) * w + x;
                        const uint8_t* rC = img + (y + dy) * w + x;
                        const uint8_t* rP = img + (y + dy + 1) * w + x;
                        for (int dx = -2; dx <= 2; ++dx) {
                            float ix = 0.5f * (static_cast<float>(rC[dx + 1]) - static_cast<float>(rC[dx - 1]));
                            float iy = 0.5f * (static_cast<float>(rP[dx]) - static_cast<float>(rM[dx]));
                            sxx += ix * ix;
                            syy += iy * iy;
                            sxy += ix * iy;
                        }
                    }
                    // Shi-Tomasi smaller eigenvalue: 0.5 * ((sxx+syy) - sqrt((sxx-syy)^2 + 4*sxy^2))
                    float diff = sxx - syy;
                    float disc = std::sqrt(diff * diff + 4.0f * sxy * sxy);
                    float lambdaMin = 0.5f * ((sxx + syy) - disc);
                    if (lambdaMin > bestScore) {
                        bestScore = lambdaMin;
                        bestX = x;
                        bestY = y;
                    }
                }
            }

            if (bestX >= 0) {
                ptsX_[activeCount_] = static_cast<float>(bestX);
                ptsY_[activeCount_] = static_cast<float>(bestY);
                activeCount_++;
            }
        }
    }
    return activeCount_;
}

bool KltTracker::trackSinglePoint(const Pyramid& srcPyr, const Pyramid& dstPyr,
                                  float sx, float sy, float& dx, float& dy) const {
    constexpr int RAD = 5; // 11x11 patch
    constexpr int PATCH = (2 * RAD + 1) * (2 * RAD + 1);
    constexpr int MAX_ITER = 8;

    float ux = sx / static_cast<float>(1 << (PYR_LEVELS - 1));
    float uy = sy / static_cast<float>(1 << (PYR_LEVELS - 1));
    float vx = ux;
    float vy = uy;

    float templ[PATCH];
    float gxArr[PATCH];
    float gyArr[PATCH];

    for (int lvl = PYR_LEVELS - 1; lvl >= 0; --lvl) {
        const int lw = srcPyr.w[lvl];
        const int lh = srcPyr.h[lvl];
        const uint8_t* src = srcPyr.img[lvl].data();
        const uint8_t* dst = dstPyr.img[lvl].data();

        if (lvl < PYR_LEVELS - 1) {
            ux *= 2.0f; uy *= 2.0f;
            vx *= 2.0f; vy *= 2.0f;
        }

        if (ux < RAD + 2 || ux >= lw - RAD - 2 || uy < RAD + 2 || uy >= lh - RAD - 2) {
            return false;
        }

        // Precompute source patch template & spatial gradients (inverse compositional LK)
        float gxx = 0.0f, gyy = 0.0f, gxy = 0.0f;
        int k = 0;
        for (int py = -RAD; py <= RAD; ++py) {
            for (int px = -RAD; px <= RAD; ++px) {
                float x = ux + px;
                float y = uy + py;
                float val = sampleBilinear(src, lw, lh, x, y);
                float gx = 0.5f * (sampleBilinear(src, lw, lh, x + 1.0f, y) - sampleBilinear(src, lw, lh, x - 1.0f, y));
                float gy = 0.5f * (sampleBilinear(src, lw, lh, x, y + 1.0f) - sampleBilinear(src, lw, lh, x, y - 1.0f));
                templ[k] = val;
                gxArr[k] = gx;
                gyArr[k] = gy;
                gxx += gx * gx;
                gyy += gy * gy;
                gxy += gx * gy;
                k++;
            }
        }

        float det = gxx * gyy - gxy * gxy;
        if (det < 1e-2f) return false;
        float invDet = 1.0f / det;

        for (int iter = 0; iter < MAX_ITER; ++iter) {
            if (vx < RAD + 1 || vx >= lw - RAD - 2 || vy < RAD + 1 || vy >= lh - RAD - 2) {
                return false;
            }
            float bx = 0.0f, by = 0.0f;
            k = 0;
            for (int py = -RAD; py <= RAD; ++py) {
                for (int px = -RAD; px <= RAD; ++px) {
                    float dVal = sampleBilinear(dst, lw, lh, vx + px, vy + py);
                    float err = templ[k] - dVal;
                    bx += err * gxArr[k];
                    by += err * gyArr[k];
                    k++;
                }
            }
            float stepX = (gyy * bx - gxy * by) * invDet;
            float stepY = (-gxy * bx + gxx * by) * invDet;
            vx += stepX;
            vy += stepY;
            if (stepX * stepX + stepY * stepY < 0.0025f) break; // < 0.05 px convergence
        }
    }

    if (vx < 6.0f || vx >= dstPyr.w[0] - 6.0f || vy < 6.0f || vy >= dstPyr.h[0] - 6.0f) {
        return false;
    }

    // Final level-0 photometric patch check (rejects false locks & occluded pixels)
    const uint8_t* src0 = srcPyr.img[0].data();
    const uint8_t* dst0 = dstPyr.img[0].data();
    const int w0 = srcPyr.w[0], h0 = srcPyr.h[0];
    float absErrSum = 0.0f;
    for (int py = -3; py <= 3; ++py) {
        for (int px = -3; px <= 3; ++px) {
            float a = sampleBilinear(src0, w0, h0, sx + px, sy + py);
            float b = sampleBilinear(dst0, w0, h0, vx + px, vy + py);
            absErrSum += std::fabs(a - b);
        }
    }
    if (absErrSum * (1.0f / 49.0f) > 22.0f) return false;

    dx = vx;
    dy = vy;
    return true;
}

int KltTracker::trackFrame(const uint8_t* gray, int w, int h,
                           float* outPrev, float* outCurr, int maxOut) {
    if (!gray || w < 32 || h < 32 || activeCount_ == 0 ||
        pyrPrev_.w[0] != w || pyrPrev_.h[0] != h) {
        return 0;
    }

    buildPyramid(gray, w, h, pyrCurr_);

    float nextX[MAX_PTS];
    float nextY[MAX_PTS];
    int kept = 0;

    for (int i = 0; i < activeCount_ && kept < maxOut; ++i) {
        float px = ptsX_[i];
        float py = ptsY_[i];
        float cx = 0.0f, cy = 0.0f;
        if (!trackSinglePoint(pyrPrev_, pyrCurr_, px, py, cx, cy)) continue;

        // Forward-backward consistency check (rejects motion-blurred & occluded points!)
        float bx = 0.0f, by = 0.0f;
        if (!trackSinglePoint(pyrCurr_, pyrPrev_, cx, cy, bx, by)) continue;
        float fbErr2 = (bx - px) * (bx - px) + (by - py) * (by - py);
        if (fbErr2 > 2.25f) continue; // > 1.5 px round-trip error

        outPrev[kept * 2] = px;
        outPrev[kept * 2 + 1] = py;
        outCurr[kept * 2] = cx;
        outCurr[kept * 2 + 1] = cy;
        nextX[kept] = cx;
        nextY[kept] = cy;
        kept++;
    }

    // Advance state to current frame
    std::swap(pyrPrev_, pyrCurr_);
    activeCount_ = kept;
    for (int i = 0; i < kept; ++i) {
        ptsX_[i] = nextX[i];
        ptsY_[i] = nextY[i];
    }
    return kept;
}
