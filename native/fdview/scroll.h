/*
 * Scroll measuring's sums, as viewer/input/ScrollMeter.kt computes them: a frame's profile, and how
 * much one profile differs from another moved by each of a range of moves. Plain C, which the
 * compiler vectorises for the profile; the differences in NEON on arm64. Included by fdview.c and
 * scroll-test.c (test.sh), which checks both against the sums written out one by one.
 */
#ifndef FDVIEW_SCROLL_H
#define FDVIEW_SCROLL_H

#include <float.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#if defined(__aarch64__)
#include <arm_neon.h>
#endif

#define SCROLL_BANDS 16 /* ScrollMeter.BANDS */
#define SCROLL_BYTES_PER_PIXEL 4

/*
 * The profile of [pixels] (rows [pitch] bytes apart, 4 bytes a pixel) into [sums]: for each row,
 * each band of columns' summed green, row after row; or, with [columns], for each column, each band
 * of rows' summed green (every [step]th row), column after column. Columns: each band of rows is
 * summed into a running row ([acc], [width] values), then written out once, so every pixel is
 * read in order (adding each pixel into its column's band, 16 values apart, cost 2.8 times as
 * much on a Cortex-A53).
 */
static inline void scroll_profile(const uint8_t *pixels, size_t pitch, int width, int height, int columns, int step,
                                  int32_t *sums, uint32_t *acc) {
    if (columns) {
        if (step < 1) step = 1;
        for (int band = 0; band < SCROLL_BANDS; band++) {
            /* The rows whose band (y * BANDS / height) is this one, from the first that is a step's. */
            int from = (int)(((int64_t)height * band + SCROLL_BANDS - 1) / SCROLL_BANDS);
            int to = (int)(((int64_t)height * (band + 1) + SCROLL_BANDS - 1) / SCROLL_BANDS);
            from += (step - from % step) % step;
            memset(acc, 0, (size_t)width * sizeof *acc);
            for (int y = from; y < to; y += step) {
                const uint8_t *row = pixels + (size_t)y * pitch + 1;
                for (int x = 0; x < width; x++) acc[x] += row[(size_t)x * SCROLL_BYTES_PER_PIXEL];
            }
            for (int x = 0; x < width; x++) sums[x * SCROLL_BANDS + band] = (int32_t)acc[x];
        }
        return;
    }
    for (int y = 0; y < height; y++) {
        const uint8_t *row = pixels + (size_t)y * pitch;
        for (int band = 0; band < SCROLL_BANDS; band++) {
            size_t from = (size_t)(width * band / SCROLL_BANDS) * SCROLL_BYTES_PER_PIXEL;
            size_t to = (size_t)(width * (band + 1) / SCROLL_BANDS) * SCROLL_BYTES_PER_PIXEL;
            int32_t sum = 0;
            for (size_t i = from + 1; i < to; i += SCROLL_BYTES_PER_PIXEL) sum += row[i];
            sums[y * SCROLL_BANDS + band] = sum;
        }
    }
}

/*
 * For each move [sign] * m, m from [min] to [max]: how much [after] differs from [before] moved by
 * it (down: positive), within lines [top] to [bottom], in the bands set in [bands] (bit n: band
 * n), on every [step]th line, each band's difference at most [cap]; the average into
 * out[m - min], FLT_MAX where nothing overlaps. Plain C.
 */
static inline void scroll_errors_c(const int32_t *before, const int32_t *after, int top, int bottom, uint32_t bands,
                                   int32_t cap, int sign, int min, int max, int step, float *out) {
    int active = 0;
    for (int k = 0; k < SCROLL_BANDS; k++) active += (bands >> k) & 1;
    for (int m = min; m <= max; m++) {
        int move = sign * m;
        int from = top > top - move ? top : top - move;
        int to = bottom < bottom - move ? bottom : bottom - move;
        int64_t sum = 0;
        int rows = 0;
        for (int y = from; y < to; y += step, rows++) {
            const int32_t *b = before + y * SCROLL_BANDS, *a = after + (y + move) * SCROLL_BANDS;
            for (int k = 0; k < SCROLL_BANDS; k++) {
                int32_t d = a[k] - b[k];
                if (d < 0) d = -d;
                if (d > cap) d = cap;
                sum += ((bands >> k) & 1) ? d : 0;
            }
        }
        int n = rows * active;
        out[m - min] = n == 0 ? FLT_MAX : (float)sum / (float)n;
    }
}

#if defined(__aarch64__)
/* As scroll_errors_c, a line's 16 bands at once (5 to 7 times faster on a Cortex-A53). */
static inline void scroll_errors_neon(const int32_t *before, const int32_t *after, int top, int bottom, uint32_t bands,
                                      int32_t cap, int sign, int min, int max, int step, float *out) {
    uint32_t mask[SCROLL_BANDS];
    int active = 0;
    for (int k = 0; k < SCROLL_BANDS; k++) {
        mask[k] = ((bands >> k) & 1) ? 0xffffffffu : 0;
        active += (bands >> k) & 1;
    }
    uint32x4_t m0 = vld1q_u32(mask), m1 = vld1q_u32(mask + 4), m2 = vld1q_u32(mask + 8), m3 = vld1q_u32(mask + 12);
    uint32x4_t c = vdupq_n_u32((uint32_t)cap);
    for (int m = min; m <= max; m++) {
        int move = sign * m;
        int from = top > top - move ? top : top - move;
        int to = bottom < bottom - move ? bottom : bottom - move;
        /* Each lane's sum stays far below 2^32: a band's difference is capped, and lines are few. */
        uint32x4_t s0 = vdupq_n_u32(0), s1 = s0, s2 = s0, s3 = s0;
        int rows = 0;
        for (int y = from; y < to; y += step, rows++) {
            const int32_t *b = before + y * SCROLL_BANDS, *a = after + (y + move) * SCROLL_BANDS;
            s0 = vaddq_u32(s0, vandq_u32(m0, vminq_u32(c, vreinterpretq_u32_s32(vabdq_s32(vld1q_s32(a), vld1q_s32(b))))));
            s1 = vaddq_u32(s1, vandq_u32(m1, vminq_u32(c, vreinterpretq_u32_s32(vabdq_s32(vld1q_s32(a + 4), vld1q_s32(b + 4))))));
            s2 = vaddq_u32(s2, vandq_u32(m2, vminq_u32(c, vreinterpretq_u32_s32(vabdq_s32(vld1q_s32(a + 8), vld1q_s32(b + 8))))));
            s3 = vaddq_u32(s3, vandq_u32(m3, vminq_u32(c, vreinterpretq_u32_s32(vabdq_s32(vld1q_s32(a + 12), vld1q_s32(b + 12))))));
        }
        uint64_t sum = vaddlvq_u32(s0) + vaddlvq_u32(s1) + vaddlvq_u32(s2) + vaddlvq_u32(s3);
        int n = rows * active;
        out[m - min] = n == 0 ? FLT_MAX : (float)sum / (float)n;
    }
}
#define scroll_errors scroll_errors_neon
#else
#define scroll_errors scroll_errors_c
#endif

#endif
