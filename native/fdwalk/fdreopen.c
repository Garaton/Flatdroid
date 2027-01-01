/*
 * libfdwalk.so: whether this process may reopen its own memfd read-only through /proc/self/fd, the
 * way Gecko's main process checks whether it can share frozen memory (MemfdReopen.kt). Android's
 * SELinux refuses it on most phones (EACCES), allows it on some. Apps under proot run in
 * Flatdroid's SELinux domain, so Flatdroid's own answer is theirs. In C because Kotlin has no
 * memfd call before Android 11.
 *
 *   check() -> 1 refused, 0 reopened or no memfd in the kernel (nothing to reopen), -1 another error
 */
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <stdio.h>
#include <sys/syscall.h>
#include <unistd.h>

#define MFD_CLOEXEC_FLAG 1U

JNIEXPORT jint JNICALL Java_com_garathon_flatdroid_launcher_MemfdReopen_check(JNIEnv *env, jclass cls) {
    (void)env;
    (void)cls;
    int fd = (int)syscall(__NR_memfd_create, "flatdroid-reopen", MFD_CLOEXEC_FLAG);
    if (fd < 0) return 0;
    char path[32];
    snprintf(path, sizeof path, "/proc/self/fd/%d", fd);
    int ro = open(path, O_RDONLY | O_CLOEXEC);
    int err = errno;
    if (ro >= 0) close(ro);
    close(fd);
    if (ro >= 0) return 0;
    return err == EACCES ? 1 : -1;
}
