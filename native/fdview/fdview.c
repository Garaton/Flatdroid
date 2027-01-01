/*
 * The embedded viewer's frames: RFB pixels read from the socket straight into one frame in memory,
 * and each update's changed area copied from it into the next buffer of a surface's queue, which
 * Android's compositor shows as it is (placed and scaled by the compositor, nothing drawn by the
 * app). Called from viewer/frames/NativeFrames.kt, on Android 10 and later only. The frame can
 * also be shared memory the compositor copies into itself ([share]), so nothing is read at all.
 */
#include <android/hardware_buffer.h>
#include <android/native_window_jni.h>
#include <android/sharedmem.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <unistd.h>

#include "scroll.h"

#define FN(name) Java_com_garathon_flatdroid_viewer_frames_NativeFrames_##name
#define BYTES_PER_PIXEL 4
/* The window's buffers, whatever the frame's own order: every device has this format. BGRA, which
 * would take a compositor's XRGB8888 frame as it is, isn't among those an app is promised, and a
 * device can show it with blue and red swapped. Swapping costs hardly more than copying (2.3 to
 * 2.4 against 2.2 ms for a full 720x1440 frame on a Cortex-A53). */
#define WINDOW_FORMAT AHARDWAREBUFFER_FORMAT_R8G8B8X8_UNORM

#define INPUT_SIZE (256 * 1024)

/*
 * The frame, and the window it is shown through. The pixels are written by the reading thread
 * only. The window is attached and detached from the main thread under [lock], which is never
 * held while posting: a post holds its own reference, so letting go of the window never waits
 * for a post that waits for the compositor. Posts (reading thread, and the main thread once on
 * attaching) take turns under [posting].
 */
struct frame {
    pthread_mutex_t lock;
    pthread_mutex_t posting;
    uint8_t *pixels; /* width x height, no padding */
    size_t mapped; /* the pixels' size when they are a shared mapping ([share]); 0 when allocated */
    int width, height;
    int bgra; /* the pixels are a shared XRGB8888 frame's: blue first */
    ANativeWindow *window;
    int window_width, window_height; /* the size its buffers were set to */
    /* The connection's reading (one reading thread): few system calls for many small rows. Each connection has its own frame, so a reader still unwinding from the last one can't share it. */
    uint8_t input[INPUT_SIZE];
    size_t input_at, input_end;
};

#define FRAME(handle) ((struct frame *)(intptr_t)(handle))

static int fill(struct frame *f, int fd) {
    for (;;) {
        ssize_t got = read(fd, f->input, sizeof f->input);
        if (got < 0 && errno == EINTR) continue;
        if (got <= 0) return -1;
        f->input_at = 0;
        f->input_end = (size_t)got;
        return 0;
    }
}

static int read_fully(struct frame *f, int fd, uint8_t *to, size_t count) {
    while (count > 0) {
        if (f->input_at == f->input_end) {
            /* Large reads skip the buffer: straight from the socket into the pixels. */
            if (count >= sizeof f->input) {
                ssize_t got = read(fd, to, count);
                if (got < 0 && errno == EINTR) continue;
                if (got <= 0) return -1;
                to += got;
                count -= (size_t)got;
                continue;
            }
            if (fill(f, fd) != 0) return -1;
        }
        size_t part = f->input_end - f->input_at;
        if (part > count) part = count;
        memcpy(to, f->input + f->input_at, part);
        f->input_at += part;
        to += part;
        count -= part;
    }
    return 0;
}

/* The next byte, or -1 when the connection ended. */
JNIEXPORT jint JNICALL FN(readByte)(JNIEnv *env, jclass cls, jint fd, jlong handle) {
    (void)env; (void)cls;
    struct frame *f = FRAME(handle);
    if (f->input_at == f->input_end && fill(f, fd) != 0) return -1;
    return f->input[f->input_at++];
}

/* Up to length bytes into a Java array: how many, or -1 when the connection ended. */
JNIEXPORT jint JNICALL FN(readBytes)(JNIEnv *env, jclass cls, jint fd, jlong handle, jbyteArray to, jint offset, jint length) {
    (void)cls;
    struct frame *f = FRAME(handle);
    if (length == 0) return 0;
    if (f->input_at == f->input_end && fill(f, fd) != 0) return -1;
    size_t part = f->input_end - f->input_at;
    if (part > (size_t)length) part = (size_t)length;
    (*env)->SetByteArrayRegion(env, to, offset, (jsize)part, (const jbyte *)(f->input + f->input_at));
    f->input_at += part;
    return (jint)part;
}


JNIEXPORT jlong JNICALL FN(create)(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    struct frame *f = calloc(1, sizeof *f);
    if (f == NULL) return 0;
    pthread_mutex_init(&f->lock, NULL);
    pthread_mutex_init(&f->posting, NULL);
    return (jlong)(intptr_t)f;
}

static void release_pixels(struct frame *f) {
    if (f->mapped != 0) munmap(f->pixels, f->mapped);
    else free(f->pixels);
    f->pixels = NULL;
    f->mapped = 0;
}

/*
 * The frame's pixels become [pixels] ([mapped] bytes of shared memory, or 0 when allocated) of a
 * new size and order of colors. Under [posting]: a post on the main thread (a new surface shows the whole
 * frame) may be copying from the old pixels, whose size its copy follows.
 */
static void swap_pixels(struct frame *f, uint8_t *pixels, size_t mapped, int width, int height, int bgra) {
    pthread_mutex_lock(&f->posting);
    pthread_mutex_lock(&f->lock);
    release_pixels(f);
    f->pixels = pixels;
    f->mapped = mapped;
    f->width = width;
    f->height = height;
    f->bgra = bgra;
    pthread_mutex_unlock(&f->lock);
    pthread_mutex_unlock(&f->posting);
}

/* The connection ended and the window is gone. */
JNIEXPORT void JNICALL FN(destroy)(JNIEnv *env, jclass cls, jlong handle) {
    (void)env; (void)cls;
    struct frame *f = FRAME(handle);
    if (f->window != NULL) ANativeWindow_release(f->window);
    pthread_mutex_destroy(&f->lock);
    pthread_mutex_destroy(&f->posting);
    release_pixels(f);
    free(f);
}

/* A new size, all black; false when there isn't the memory for it. */
JNIEXPORT jboolean JNICALL FN(resize)(JNIEnv *env, jclass cls, jlong handle, jint width, jint height) {
    (void)env; (void)cls;
    struct frame *f = FRAME(handle);
    uint8_t *pixels = calloc((size_t)width * (size_t)height, BYTES_PER_PIXEL);
    if (pixels == NULL) return JNI_FALSE;
    swap_pixels(f, pixels, 0, width, height, 0);
    return JNI_TRUE;
}

/*
 * A new size whose pixels are shared memory, all black: memfd ([memfd], kernel 3.17 and later) or
 * ashmem. The descriptor, for the compositor to copy frames into, or -1. The caller owns it; the
 * frame keeps its own mapping.
 */
JNIEXPORT jint JNICALL FN(share)(JNIEnv *env, jclass cls, jlong handle, jint width, jint height, jboolean memfd, jboolean bgra) {
    (void)env; (void)cls;
    struct frame *f = FRAME(handle);
    if (width <= 0 || height <= 0) return -1;
    size_t size = (size_t)width * (size_t)height * BYTES_PER_PIXEL;
    int fd;
    if (memfd) {
        /* Sealed against shrinking: the compositor can't take pages from under this process. */
        fd = (int)syscall(__NR_memfd_create, "flatdroid-frame", 1 /* MFD_CLOEXEC */ | 2 /* MFD_ALLOW_SEALING */);
        if (fd >= 0 && (ftruncate(fd, (off_t)size) != 0 || fcntl(fd, F_ADD_SEALS, F_SEAL_SHRINK | F_SEAL_GROW | F_SEAL_SEAL) != 0)) {
            close(fd);
            fd = -1;
        }
    }
    /* Where the kernel has no memfd (before 3.17): ashmem, whose size is fixed once set. */
    if (!memfd || fd < 0) fd = ASharedMemory_create("flatdroid-frame", size);
    if (fd < 0) return -1;
    void *pixels = mmap(NULL, size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (pixels == MAP_FAILED) {
        close(fd);
        return -1;
    }
    swap_pixels(f, pixels, size, width, height, bgra);
    return fd;
}

/* Reads a Raw rectangle from fd into the frame; 0, or -1 when the connection ended. */
JNIEXPORT jint JNICALL FN(readRect)(JNIEnv *env, jclass cls, jint fd, jlong handle, jint x, jint y, jint width, jint height) {
    (void)env; (void)cls;
    struct frame *f = FRAME(handle);
    size_t pitch = (size_t)f->width * BYTES_PER_PIXEL, row = (size_t)width * BYTES_PER_PIXEL;
    uint8_t *to = f->pixels + (size_t)y * pitch + (size_t)x * BYTES_PER_PIXEL;
    if (row == pitch) return read_fully(f, fd, to, row * (size_t)height);
    for (jint r = 0; r < height; r++, to += pitch) {
        if (read_fully(f, fd, to, row) != 0) return -1;
    }
    return 0;
}

/* CopyRect within the frame, in the row order that never overwrites a source row first. */
JNIEXPORT void JNICALL FN(moveRect)(JNIEnv *env, jclass cls, jlong handle, jint sx, jint sy,
                                    jint x, jint y, jint width, jint height) {
    (void)env; (void)cls;
    struct frame *f = FRAME(handle);
    size_t pitch = (size_t)f->width * BYTES_PER_PIXEL, row = (size_t)width * BYTES_PER_PIXEL;
    for (jint i = 0; i < height; i++) {
        jint r = sy < y ? height - 1 - i : i;
        memmove(f->pixels + (size_t)(y + r) * pitch + (size_t)x * BYTES_PER_PIXEL,
                f->pixels + (size_t)(sy + r) * pitch + (size_t)sx * BYTES_PER_PIXEL, row);
    }
}

/* As ScrollMeter.profile ([scroll_profile]): of the frame as it is. False when out is too small. */
JNIEXPORT jboolean JNICALL FN(profile)(JNIEnv *env, jclass cls, jlong handle, jboolean columns, jint step, jintArray out) {
    (void)cls;
    struct frame *f = FRAME(handle);
    jsize need = (columns ? f->width : f->height) * SCROLL_BANDS;
    if (f->pixels == NULL || (*env)->GetArrayLength(env, out) < need) return JNI_FALSE;
    uint32_t *acc = NULL;
    if (columns && (acc = malloc((size_t)f->width * sizeof *acc)) == NULL) return JNI_FALSE;
    jint *sums = (*env)->GetPrimitiveArrayCritical(env, out, NULL);
    if (sums != NULL) {
        scroll_profile(f->pixels, (size_t)f->width * BYTES_PER_PIXEL, f->width, f->height, columns, step, sums, acc);
        (*env)->ReleasePrimitiveArrayCritical(env, out, sums, 0);
    }
    free(acc);
    return sums != NULL;
}

/* The frame's pixels into [out] (its whole size), for debug builds' scroll recordings. False when out is too small. */
JNIEXPORT jboolean JNICALL FN(copyPixels)(JNIEnv *env, jclass cls, jlong handle, jbyteArray out) {
    (void)cls;
    struct frame *f = FRAME(handle);
    jsize size = f->width * f->height * BYTES_PER_PIXEL;
    if (f->pixels == NULL || (*env)->GetArrayLength(env, out) < size) return JNI_FALSE;
    (*env)->SetByteArrayRegion(env, out, 0, size, (const jbyte *)f->pixels);
    return JNI_TRUE;
}

/*
 * As ScrollMeter's search ([scroll_errors]): [before] and [after] are profiles of [lines] lines,
 * [out] gets one value for each move from [min] to [max]. False when the arguments don't fit them.
 */
JNIEXPORT jboolean JNICALL FN(errors)(JNIEnv *env, jclass cls, jintArray before, jintArray after, jint lines,
                                      jint top, jint bottom, jint bands, jint cap, jint sign, jint min, jint max,
                                      jint step, jfloatArray out) {
    (void)cls;
    if (lines <= 0 || top < 0 || bottom > lines || top > bottom || min < 0 || max < min || max > lines || step < 1 ||
        (sign != 1 && sign != -1) || cap < 1 || (int64_t)lines * SCROLL_BANDS > (*env)->GetArrayLength(env, before) ||
        (int64_t)lines * SCROLL_BANDS > (*env)->GetArrayLength(env, after) || max - min + 1 > (*env)->GetArrayLength(env, out))
        return JNI_FALSE;
    jint *b = (*env)->GetPrimitiveArrayCritical(env, before, NULL);
    jint *a = b != NULL ? (*env)->GetPrimitiveArrayCritical(env, after, NULL) : NULL;
    jfloat *o = a != NULL ? (*env)->GetPrimitiveArrayCritical(env, out, NULL) : NULL;
    if (o != NULL) scroll_errors(b, a, top, bottom, (uint32_t)bands, cap, sign, min, max, step, o);
    if (o != NULL) (*env)->ReleasePrimitiveArrayCritical(env, out, o, 0);
    if (a != NULL) (*env)->ReleasePrimitiveArrayCritical(env, after, a, JNI_ABORT);
    if (b != NULL) (*env)->ReleasePrimitiveArrayCritical(env, before, b, JNI_ABORT);
    return o != NULL;
}

/* Frames are shown through [surface] from now on (null: nowhere). False when it can't be used. */
JNIEXPORT jboolean JNICALL FN(attach)(JNIEnv *env, jclass cls, jlong handle, jobject surface) {
    (void)cls;
    struct frame *f = FRAME(handle);
    ANativeWindow *window = surface != NULL ? ANativeWindow_fromSurface(env, surface) : NULL;
    pthread_mutex_lock(&f->lock);
    ANativeWindow *old = f->window;
    f->window = window;
    f->window_width = f->window_height = 0;
    pthread_mutex_unlock(&f->lock);
    if (old != NULL) ANativeWindow_release(old); /* a post still holding it keeps its own reference */
    return surface == NULL || window != NULL;
}

/* A row of XRGB8888 pixels ([bytes] long, blue first) as RGBX: a loop the compiler makes vector code of. */
static void copy_swapped(uint8_t *to, const uint8_t *from, size_t bytes) {
    const uint32_t *s = (const uint32_t *)from;
    uint32_t *d = (uint32_t *)to;
    for (size_t i = 0; i < bytes / BYTES_PER_PIXEL; i++) {
        uint32_t p = s[i]; /* little-endian: 0xXXRRGGBB */
        d[i] = 0xff000000u | (p & 0x0000ff00u) | ((p >> 16) & 0xffu) | ((p & 0xffu) << 16);
    }
}

/*
 * Shows the frame, which changed within the rectangle given. The window's next buffer gets that
 * area from the frame and the rest from its last buffer; where it has none (a new window or
 * size), it asks for more and gets all of the frame. Waits while the compositor holds all of the
 * window's buffers.
 */
JNIEXPORT void JNICALL FN(post)(JNIEnv *env, jclass cls, jlong handle, jint left, jint top, jint right, jint bottom) {
    (void)env; (void)cls;
    struct frame *f = FRAME(handle);
    pthread_mutex_lock(&f->posting);
    pthread_mutex_lock(&f->lock);
    ANativeWindow *window = f->window;
    int resized = 0;
    if (window != NULL) {
        ANativeWindow_acquire(window);
        resized = f->width != f->window_width || f->height != f->window_height;
        f->window_width = f->width;
        f->window_height = f->height;
    }
    pthread_mutex_unlock(&f->lock);
    if (window == NULL || f->pixels == NULL) {
        if (window != NULL) ANativeWindow_release(window);
        pthread_mutex_unlock(&f->posting);
        return;
    }
    if (resized) ANativeWindow_setBuffersGeometry(window, f->width, f->height, WINDOW_FORMAT);
    if (left < 0) left = 0;
    if (top < 0) top = 0;
    if (right > f->width) right = f->width;
    if (bottom > f->height) bottom = f->height;
    if (right <= left || bottom <= top) left = top = right = bottom = 0;
    ANativeWindow_Buffer out;
    ARect dirty = { left, top, right, bottom };
    if (ANativeWindow_lock(window, &out, &dirty) == 0) {
        if (out.width == f->width && out.height == f->height) {
            size_t pitch = (size_t)f->width * BYTES_PER_PIXEL, out_pitch = (size_t)out.stride * BYTES_PER_PIXEL;
            size_t row = (size_t)(dirty.right - dirty.left) * BYTES_PER_PIXEL;
            const uint8_t *s = f->pixels + (size_t)dirty.top * pitch + (size_t)dirty.left * BYTES_PER_PIXEL;
            uint8_t *d = (uint8_t *)out.bits + (size_t)dirty.top * out_pitch + (size_t)dirty.left * BYTES_PER_PIXEL;
            for (int y = dirty.top; y < dirty.bottom; y++, s += pitch, d += out_pitch) {
                if (f->bgra) copy_swapped(d, s, row);
                else memcpy(d, s, row);
            }
        }
        ANativeWindow_unlockAndPost(window);
    }
    ANativeWindow_release(window);
    pthread_mutex_unlock(&f->posting);
}
