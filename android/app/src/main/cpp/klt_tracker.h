#pragma once

#include <cstdint>
#include <vector>

/**
 * Lightweight, zero-dependency C++17 3-level Pyramidal Lucas-Kanade (KLT) optical flow tracker
 * with grid-bucketed Shi-Tomasi corner seeding and forward-backward consistency checking.
 * Designed for 1.5-3.0 ms per frame on 640x360 mobile ARM64 Y-planes.
 */
class KltTracker {
public:
    static constexpr int MAX_PTS = 64;
    static constexpr int PYR_LEVELS = 4;

    KltTracker() = default;

    void reset();

    bool hasActiveFeatures() const { return activeCount_ >= 8; }
    int activeCount() const { return activeCount_; }

    /**
     * Builds pyramid for `gray` (w x h) and seeds up to MAX_PTS evenly distributed
     * Shi-Tomasi corners inside `[x0, y0, x1, y1]`. Returns number of seeded points.
     */
    int seedFeatures(const uint8_t* gray, int w, int h, int x0, int y0, int x1, int y1);

    /**
     * Tracks active features from the previous frame into `gray` (w x h) with 3-level
     * pyramidal LK + forward-backward consistency check (< 1.5 px).
     * Writes surviving `(prevX, prevY)` and `(currX, currY)` into `outPrev` and `outCurr`,
     * updates internal state to the new frame, and returns count of tracked pairs.
     */
    int trackFrame(const uint8_t* gray, int w, int h,
                   float* outPrev, float* outCurr, int maxOut);

private:
    struct Pyramid {
        int w[PYR_LEVELS] = {0};
        int h[PYR_LEVELS] = {0};
        std::vector<uint8_t> img[PYR_LEVELS];
    };

    void buildPyramid(const uint8_t* gray, int w, int h, Pyramid& pyr);
    bool trackSinglePoint(const Pyramid& srcPyr, const Pyramid& dstPyr,
                          float sx, float sy, float& dx, float& dy) const;

    Pyramid pyrPrev_;
    Pyramid pyrCurr_;
    float ptsX_[MAX_PTS] = {0};
    float ptsY_[MAX_PTS] = {0};
    int activeCount_ = 0;
};
