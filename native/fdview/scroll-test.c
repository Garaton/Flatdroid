/*
 * Checks scroll.h: the profile against each pixel added to its band directly, and the search's
 * differences, plain and NEON, against the same sums written out as ScrollMeter's Area.error has
 * them. Exits non-zero on the first difference.
 */
#include <stdio.h>

#include "scroll.h"

static uint32_t seed = 12345;
static uint32_t next(void) {
    seed = seed * 1103515245u + 12345u;
    return seed >> 8;
}

static int fail(const char *what, int a, int b) {
    printf("FAIL %s (%d, %d)\n", what, a, b);
    return 1;
}

/* Every pixel added to its band one by one: rows' bands by column, or columns' bands by row (every [step]th). */
static void reference_profile(const uint8_t *px, int w, int h, int columns, int step, int32_t *sums) {
    memset(sums, 0, sizeof(int32_t) * (size_t)(columns ? w : h) * SCROLL_BANDS);
    for (int y = 0; y < h; y++) {
        for (int x = 0; x < w; x++) {
            int g = px[((size_t)y * w + x) * 4 + 1];
            if (columns) {
                if (y % step == 0) sums[x * SCROLL_BANDS + (int)((int64_t)y * SCROLL_BANDS / h)] += g;
            } else {
                int band = 0;
                while (band < SCROLL_BANDS - 1 && x >= w * (band + 1) / SCROLL_BANDS) band++;
                if (x >= w * band / SCROLL_BANDS) sums[y * SCROLL_BANDS + band] += g;
            }
        }
    }
}

/* As ScrollMeter's Area.error, one move. */
static float reference_error(const int32_t *before, const int32_t *after, int top, int bottom, uint32_t bands, int32_t cap,
                             int move, int step) {
    int from = top > top - move ? top : top - move, to = bottom < bottom - move ? bottom : bottom - move;
    int64_t sum = 0;
    int n = 0;
    for (int y = from; y < to; y += step) {
        for (int k = 0; k < SCROLL_BANDS; k++) {
            if (!((bands >> k) & 1)) continue;
            int32_t d = after[(y + move) * SCROLL_BANDS + k] - before[y * SCROLL_BANDS + k];
            if (d < 0) d = -d;
            sum += d < cap ? d : cap;
            n++;
        }
    }
    return n == 0 ? FLT_MAX : (float)sum / (float)n;
}

int main(void) {
    static const int sizes[][2] = {{540, 1020}, {541, 1021}, {1020, 480}, {17, 33}, {810, 1650}};
    int failures = 0;
    for (unsigned s = 0; s < sizeof sizes / sizeof *sizes; s++) {
        int w = sizes[s][0], h = sizes[s][1];
        uint8_t *px = malloc((size_t)w * h * 4);
        int lines = w > h ? w : h;
        int32_t *got = malloc(sizeof(int32_t) * (size_t)lines * SCROLL_BANDS);
        int32_t *want = malloc(sizeof(int32_t) * (size_t)lines * SCROLL_BANDS);
        uint32_t *acc = malloc(sizeof(uint32_t) * (size_t)w);
        for (size_t i = 0; i < (size_t)w * h * 4; i++) px[i] = (uint8_t)next();
        for (int columns = 0; columns <= 1; columns++) {
            for (int step = 1; step <= (columns ? 4 : 1); step++) {
                scroll_profile(px, (size_t)w * 4, w, h, columns, step, got, acc);
                reference_profile(px, w, h, columns, step, want);
                int n = (columns ? w : h) * SCROLL_BANDS;
                for (int i = 0; i < n; i++)
                    if (got[i] != want[i]) { failures += fail(columns ? "profile across" : "profile down", w, i); break; }
            }
        }
        /* The search: the down profile against itself moved, with noise. */
        reference_profile(px, w, h, 0, 1, want);
        for (int y = 0; y < h; y++)
            for (int k = 0; k < SCROLL_BANDS; k++) got[y * SCROLL_BANDS + k] = want[((y + 7) % h) * SCROLL_BANDS + k] + (int32_t)(next() % 9) - 4;
        float *e = malloc(sizeof(float) * (size_t)(h + 1)), *ec = malloc(sizeof(float) * (size_t)(h + 1));
        for (int round = 0; round < 200 && !failures; round++) {
            int top = (int)(next() % (h / 2)), bottom = h - (int)(next() % (h / 2));
            uint32_t bands = next() & 0xffff;
            if (round % 7 == 0) bands = 0xffff;
            int32_t cap = 1 + (int32_t)(next() % 3000);
            int sign = next() & 1 ? 1 : -1;
            int min = (int)(next() % (h / 3)), max = min + (int)(next() % (h / 3));
            int step = 1 + (int)(next() % 5);
            scroll_errors_c(want, got, top, bottom, bands, cap, sign, min, max, step, ec);
            scroll_errors(want, got, top, bottom, bands, cap, sign, min, max, step, e);
            for (int m = min; m <= max; m++) {
                float r = reference_error(want, got, top, bottom, bands, cap, sign * m, step);
                if (ec[m - min] != r) { failures += fail("errors, plain", round, m); break; }
                if (e[m - min] != r) { failures += fail("errors", round, m); break; }
            }
        }
        free(px); free(got); free(want); free(acc); free(e); free(ec);
        if (failures) return 1;
    }
    printf("ok%s\n",
#if defined(__aarch64__)
           " (NEON)"
#else
           ""
#endif
    );
    return 0;
}
