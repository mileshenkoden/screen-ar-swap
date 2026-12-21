#include <stdio.h>
#include <stdlib.h>
#include <stdint.h>
#include <string.h>
#include <math.h>
#include "apriltag.h"
#include "tag25h9.h"
#include "common/image_u8.h"
#include "common/zarray.h"

// Exact copy of our Swift `AprilTag25h9` bit table and rendering logic
// to prove 100% bit-for-bit compatibility with official C `AprilRobotics/apriltag`.
static const uint64_t SWIFT_CODES[4] = {
    0x000000000156f1f4ULL,
    0x0000000001f28cd5ULL,
    0x00000000016ce32cULL,
    0x0000000001ea379cULL
};
static const int BIT_X[25] = {
    1, 2, 3, 4, 2, 3, 5, 5, 5, 5,
    4, 4, 5, 4, 3, 2, 4, 3, 1, 1,
    1, 1, 2, 2, 3
};
static const int BIT_Y[25] = {
    1, 1, 1, 1, 2, 2, 1, 2, 3, 4,
    2, 3, 5, 5, 5, 5, 4, 4, 5, 4,
    3, 2, 4, 3, 3
};

static void draw_swift_tag(image_u8_t* im, int id, int ox, int oy, int cell_px) {
    uint8_t grid[9][9];
    memset(grid, 0, sizeof(grid));
    for (int i = 0; i < 9; ++i) {
        grid[0][i] = 0xEE;
        grid[8][i] = 0xEE;
        grid[i][0] = 0xEE;
        grid[i][8] = 0xEE;
    }
    uint64_t code = SWIFT_CODES[id];
    for (int i = 0; i < 25; ++i) {
        if (code & (1ULL << (24 - i))) {
            grid[BIT_Y[i] + 1][BIT_X[i] + 1] = 0xEE;
        }
    }
    for (int gy = 0; gy < 9; ++gy) {
        for (int gx = 0; gx < 9; ++gx) {
            uint8_t val = grid[gy][gx];
            for (int dy = 0; dy < cell_px; ++dy) {
                for (int dx = 0; dx < cell_px; ++dx) {
                    int px = ox + gx * cell_px + dx;
                    int py = oy + gy * cell_px + dy;
                    im->buf[py * im->stride + px] = val;
                }
            }
        }
    }
}

int main(void) {
    // Render a simulated 960x540 camera frame containing all 4 Swift corner markers
    const int W = 960, H = 540, cell = 8; // 72x72 px markers (56x56 black border)
    image_u8_t* im = image_u8_create(W, H);
    memset(im->buf, 40, (size_t)im->stride * im->height); // Dark IDE background

    int pos[4][2] = {
        { 40, 30 },                 // ID 0: TL
        { W - 40 - 72, 30 },        // ID 1: TR
        { W - 40 - 72, H - 30 - 72 }, // ID 2: BR
        { 40, H - 30 - 72 }         // ID 3: BL
    };
    for (int id = 0; id < 4; ++id) {
        draw_swift_tag(im, id, pos[id][0], pos[id][1], cell);
    }

    apriltag_family_t* tf = tag25h9_create();
    apriltag_detector_t* td = apriltag_detector_create();
    apriltag_detector_add_family_bits(td, tf, 1);
    td->quad_decimate = 1.0f;
    td->refine_edges = 1;

    zarray_t* dets = apriltag_detector_detect(td, im);
    int n = zarray_size(dets);
    printf("Detected %d/4 tags\n", n);
    if (n != 4) {
        fprintf(stderr, "FAIL: Expected 4 detections, got %d\n", n);
        return 1;
    }

    int seen[4] = {0, 0, 0, 0};
    for (int i = 0; i < n; ++i) {
        apriltag_detection_t* d = NULL;
        zarray_get(dets, i, &d);
        if (d->id < 0 || d->id > 3 || d->hamming != 0) {
            fprintf(stderr, "FAIL: Unexpected id=%d hamming=%d\n", d->id, d->hamming);
            return 1;
        }
        seen[d->id] = 1;

        // Expected 7x7 black border corners:
        // p[0] = BL (x0, y1), p[1] = BR (x1, y1), p[2] = TR (x1, y0), p[3] = TL (x0, y0)
        double x0 = pos[d->id][0] + cell;
        double y0 = pos[d->id][1] + cell;
        double x1 = pos[d->id][0] + 8 * cell;
        double y1 = pos[d->id][1] + 8 * cell;
        double exp_x[4] = { x0, x1, x1, x0 };
        double exp_y[4] = { y1, y1, y0, y0 };

        double max_err = 0.0;
        for (int c = 0; c < 4; ++c) {
            double err = hypot(d->p[c][0] - exp_x[c], d->p[c][1] - exp_y[c]);
            if (err > max_err) max_err = err;
        }
        printf("  ID %d: hamming=%d margin=%.1f max_corner_err=%.3f px\n",
               d->id, d->hamming, d->decision_margin, max_err);
        if (max_err > 1.0) {
            fprintf(stderr, "FAIL: Corner mismatch for ID %d (err=%.3f px)\n", d->id, max_err);
            return 1;
        }
    }

    for (int id = 0; id < 4; ++id) {
        if (!seen[id]) {
            fprintf(stderr, "FAIL: Missing ID %d\n", id);
            return 1;
        }
    }

    apriltag_detections_destroy(dets);
    apriltag_detector_destroy(td);
    tag25h9_destroy(tf);
    image_u8_destroy(im);
    printf("ALL 4 SWIFT APRILTAG MARKERS VERIFIED BIT-EXACT & CORNER-EXACT!\n");
    return 0;
}
