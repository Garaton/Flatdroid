/*
 * fduevent: the device event socket's stand-in alone (fduevent.h), for apps without cameras in
 * device mode (fdv4l2.c has the same socket() with its V4L2 devices).
 *
 * Only socket() is wrapped, so every other call keeps the C library's own behavior (cancellation
 * points among them). No C library, like fdv4l2: one library loads into any root's programs. Only
 * errno is the program's own (__errno_location, which glibc and musl export).
 */
#include "fduevent.h"

#define V __attribute__((visibility("default")))

extern int *__errno_location(void);

V int socket(int domain, int type, int protocol)
{
    long fd = uevent_socket(domain, type, protocol);
    if (fd < 0 && fd > -4096) {
        *__errno_location() = (int)-fd;
        return -1;
    }
    return (int)fd;
}
