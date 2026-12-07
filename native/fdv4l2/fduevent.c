/*
 * fduevent: the device event socket's stand-in alone, for apps without cameras in device mode
 * (fdv4l2.c has the same socket() with its V4L2 devices).
 *
 * Android refuses apps the kernel's device event socket (NETLINK_KOBJECT_UEVENT, EACCES), and
 * libudev's udev_monitor_new_from_netlink() then gives no monitor, which programs use unchecked:
 * camera programs watching for new devices, and libusb, which gets no context without one, as
 * scanner backends do. A refused one becomes a routing netlink socket, which carries no device
 * events: libudev receives the routing messages it may get (a network link changing) as invalid
 * and drops them, and the monitor stays quiet.
 *
 * Only socket() is wrapped, so every other call keeps the C library's own behavior (cancellation
 * points among them). No C library, like fdv4l2: one library loads into any root's programs. Only
 * errno is the program's own (__errno_location, which glibc and musl export).
 */
#include <asm/unistd.h>
#include <linux/errno.h>
#include <linux/netlink.h>

#ifndef AF_NETLINK
#define AF_NETLINK 16
#endif

#define V __attribute__((visibility("default")))

extern int *__errno_location(void);

static long syscall3(long n, long a, long b, long c)
{
#if defined(__aarch64__)
    register long x8 __asm__("x8") = n;
    register long x0 __asm__("x0") = a;
    register long x1 __asm__("x1") = b;
    register long x2 __asm__("x2") = c;
    __asm__ volatile("svc 0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2) : "memory");
    return x0;
#elif defined(__x86_64__)
    long ret;
    __asm__ volatile("syscall" : "=a"(ret) : "a"(n), "D"(a), "S"(b), "d"(c) : "rcx", "r11", "memory");
    return ret;
#else
#error "unsupported architecture"
#endif
}

V int socket(int domain, int type, int protocol)
{
    long fd = syscall3(__NR_socket, domain, type, protocol);
    if (fd == -EACCES && domain == AF_NETLINK && protocol == NETLINK_KOBJECT_UEVENT)
        fd = syscall3(__NR_socket, domain, type, NETLINK_ROUTE);
    if (fd < 0 && fd > -4096) {
        *__errno_location() = (int)-fd;
        return -1;
    }
    return (int)fd;
}
