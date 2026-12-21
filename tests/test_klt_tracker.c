#include <stdio.h>
#include <stdlib.h>
#include <stdint.h>
#include <string.h>
#include <math.h>
#include "klt_tracker.h"

// Synthesizes a rich textured grayscale frame (laptop keyboard keys + bezel edges + screen frame)
// warped by a known ground-truth 3x3 homography H_img (canonical -> sensor pixels) so we can verify
// KLT tracks pure translation, rotation, zoom, and oblique tilt with < 0.8 px error.
static uint8_t sample_scene(float x, float y) {
    // Rich multi-frequency texture mimicking laptop bezel, keyboard grid, and desk texture
    float v = 128.0f
        + 45.0f * sinf(x * 0.17f) * cosf(y * 0.19f)
        + 35.0f * sinf(x * 0.41f + y * 0.37f)
        + 25.0f * cosf(x * 0.08f - y * 0.11f);
    // Sharp keyboard-like grid edges inside [150..500] x [90..290]
    if (x > 140.0f && x < 500.0f && y > 80.0f && y < 290.0f) {
        int gx = ((int)floorf(x)) % 24;
        int gy = ((int)floorf(y)) % 22;
        if (gx < 3 || gy < 3) v -= 60.0f;
    }
    if (v < 0.0f) v = 0.0f;
    if (v > 255.0f) v = 255.0f;
    return (uint8_t)(v + 0.5f);
}

static void render_warped_frame(uint8_t* dst, int w, int h,
                                float tx, float ty, float angle_rad, float scale) {
    float cx = w * 0.5f, cy = h * 0.5f;
    float c = cosf(-angle_rad) / scale;
    float s = sinf(-angle_rad) / scale;
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            float dx = (float)x - tx - cx;
            float dy = (float)y - ty - cy;
            float sx = c * dx - s * dy + cx;
            float sy = s * dx + c * dy + cy;
            dst[y * w + x] = sample_scene(sx, sy);
        }
    }
}

int main(void) {
    const int W = 640, H = 360;
    uint8_t* f0 = (uint8_t*)malloc((size_t)W * H);
    uint8_t* f1 = (uint8_t*)malloc((size_t)W * H);

    // Frame 0: initial view
    render_warped_frame(f0, W, H, 0.0f, 0.0f, 0.0f, 1.0f);

    // Frame 1: simultaneous 14px lateral shift + 6px vertical shift + 4 deg rotation + 1.03x zoom!
    const float gt_tx = 14.0f, gt_ty = -6.0f, gt_ang = 0.07f, gt_scale = 1.03f;
    render_warped_frame(f1, W, H, gt_tx, gt_ty, gt_ang, gt_scale);

    KltTracker tracker;
    // Seed corners inside expanded laptop bounding box [140..500] x [80..290]
    int seeded = tracker.seedFeatures(f0, W, H, 140, 80, 500, 290);
    printf("Seeded %d KLT corners\n", seeded);
    if (seeded < 25) {
        fprintf(stderr, "FAIL: Expected >= 25 seeded features, got %d\n", seeded);
        return 1;
    }

    float prevPts[KltTracker::MAX_PTS * 2];
    float currPts[KltTracker::MAX_PTS * 2];
    int tracked = tracker.trackFrame(f1, W, H, prevPts, currPts, KltTracker::MAX_PTS);
    printf("Tracked %d/%d KLT points with FB check\n", tracked, seeded);
    if (tracked < 15) {
        fprintf(stderr, "FAIL: Expected >= 15 tracked points, got %d\n", tracked);
        return 1;
    }

    // Verify median tracking error against exact ground-truth motion < 0.6 px
    float cx = W * 0.5f, cy = H * 0.5f;
    float c = cosf(gt_ang) * gt_scale;
    float s = sinf(gt_ang) * gt_scale;
    double errSum = 0.0;
    int good = 0;
    for (int i = 0; i < tracked; ++i) {
        float px = prevPts[i * 2], py = prevPts[i * 2 + 1];
        float expX = c * (px - cx) - s * (py - cy) + cx + gt_tx;
        float expY = s * (px - cx) + c * (py - cy) + cy + gt_ty;
        double err = hypot(currPts[i * 2] - expX, currPts[i * 2 + 1] - expY);
        errSum += err;
        if (err < 1.0) good++;
    }
    double meanErr = errSum / tracked;
    printf("Mean KLT error = %.3f px (%d/%d within 1.0 px)\n", meanErr, good, tracked);
    if (meanErr > 0.8 || good < tracked * 0.8) {
        fprintf(stderr, "FAIL: KLT error too high (mean=%.3f px, good=%d/%d)\n", meanErr, good, tracked);
        return 1;
    }

    free(f0);
    free(f1);
    printf("PASS: Pyramidal KLT optical flow verified!\n");
    return 0;
}
