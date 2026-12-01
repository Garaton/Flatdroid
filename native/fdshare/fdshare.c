/*
 * The shared frame a Wayland session's compositor copies into, for the viewer before Android 10
 * (viewer/frames/SharedPixels.kt; Android 10 and later map it as NativeFrames' own frame in fdview):
 * shared memory (memfd, or ashmem where the kernel has no memfd) mapped here, and each changed area
 * copied out into the framebuffer's pixels, which TileFrames draws, as an RFB update's pixels are read.
 */
#include <dlfcn.h>
#include <fcntl.h>
#include <jni.h>
#include <linux/ashmem.h>
#include <stdint.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <unistd.h>

#define FN(name) Java_com_garathon_flatdroid_viewer_frames_SharedPixels_##name
#define BYTES_PER_PIXEL 4

static int ashmem(size_t size) {
    /*
     * ASharedMemory_create from Android 8.0 (Android 10 and later refuse /dev/ashmem to apps). Looked
     * up in libandroid.so itself: this library doesn't link it, so RTLD_DEFAULT doesn't find it.
     */
    void *android = dlopen("libandroid.so", RTLD_NOW);
    int (*create)(const char *, size_t) = android == NULL ? NULL : (int (*)(const char *, size_t))dlsym(android, "ASharedMemory_create");
    if (create != NULL) {
        int fd = create("flatdroid-frame", size);
        dlclose(android);
        return fd;
    }
    if (android != NULL) dlclose(android);
    int fd = open("/dev/ashmem", O_RDWR | O_CLOEXEC);
    if (fd < 0) return -1;
    if (ioctl(fd, ASHMEM_SET_NAME, "flatdroid-frame") < 0 || ioctl(fd, ASHMEM_SET_SIZE, size) < 0) {
        close(fd);
        return -1;
    }
    return fd;
}

/*
 * Shared memory of [size] bytes mapped here: out[0] the descriptor (the caller's to close once
 * sent), out[1] the mapping. False when there is none. With [memfd], memfd sealed against
 * resizing, so the compositor can't take pages from under this process; where the kernel has none
 * (before 3.17), and without [memfd], ashmem, whose size is fixed once set.
 */
JNIEXPORT jboolean JNICALL FN(create)(JNIEnv *env, jclass cls, jlong size, jboolean memfd, jlongArray out) {
    (void)cls;
    if (size <= 0) return JNI_FALSE;
    int fd;
    if (memfd) {
        fd = (int)syscall(__NR_memfd_create, "flatdroid-frame", 1 /* MFD_CLOEXEC */ | 2 /* MFD_ALLOW_SEALING */);
        if (fd >= 0 && (ftruncate(fd, (off_t)size) != 0 || fcntl(fd, 1033 /* F_ADD_SEALS */, 2 | 4 | 1 /* SHRINK, GROW, SEAL */) != 0)) {
            close(fd);
            fd = -1;
        }
    }
    if (!memfd || fd < 0) fd = ashmem((size_t)size);
    if (fd < 0) return JNI_FALSE;
    void *pixels = mmap(NULL, (size_t)size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (pixels == MAP_FAILED) {
        close(fd);
        return JNI_FALSE;
    }
    jlong values[2] = { fd, (jlong)(intptr_t)pixels };
    (*env)->SetLongArrayRegion(env, out, 0, 2, values);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL FN(release)(JNIEnv *env, jclass cls, jlong pixels, jlong size) {
    (void)env; (void)cls;
    if (pixels != 0) munmap((void *)(intptr_t)pixels, (size_t)size);
}

/* Whether any of the ARGB8888 pixels at [pixels] ([size] bytes) shows: a pointer image that isn't empty. */
JNIEXPORT jboolean JNICALL FN(anyOpaque)(JNIEnv *env, jclass cls, jlong pixels, jlong size) {
    (void)env; (void)cls;
    const uint32_t *p = (const uint32_t *)(intptr_t)pixels;
    for (jlong i = 0; i < size / 4; i++) {
        if (p[i] & 0xff000000u) return JNI_TRUE;
    }
    return JNI_FALSE;
}

/*
 * The rectangle [left, top, right, bottom) of the [width]-wide shared frame at [pixels] into [to]
 * (the framebuffer's RGBX bytes, same size): as it is, or from XRGB8888's bytes (blue first) with
 * [bgra]. The rectangle is the caller's, already clipped to the frame.
 */
JNIEXPORT void JNICALL FN(copy)(JNIEnv *env, jclass cls, jlong pixels, jint width, jbyteArray to,
                                jint left, jint top, jint right, jint bottom, jboolean bgra) {
    (void)cls;
    if (right <= left || bottom <= top) return;
    uint8_t *dst = (*env)->GetPrimitiveArrayCritical(env, to, NULL);
    if (dst == NULL) return;
    const uint8_t *src = (const uint8_t *)(intptr_t)pixels;
    size_t pitch = (size_t)width * BYTES_PER_PIXEL;
    size_t row = (size_t)(right - left) * BYTES_PER_PIXEL;
    for (jint y = top; y < bottom; y++) {
        size_t at = (size_t)y * pitch + (size_t)left * BYTES_PER_PIXEL;
        if (!bgra) {
            memcpy(dst + at, src + at, row);
            continue;
        }
        const uint32_t *s = (const uint32_t *)(src + at);
        uint32_t *d = (uint32_t *)(dst + at);
        for (jint x = left; x < right; x++, s++, d++) {
            uint32_t p = *s; /* little-endian XRGB8888: 0xXXRRGGBB */
            *d = 0xff000000u | (p & 0x0000ff00u) | ((p >> 16) & 0xffu) | ((p & 0xffu) << 16);
        }
    }
    (*env)->ReleasePrimitiveArrayCritical(env, to, dst, 0);
}
