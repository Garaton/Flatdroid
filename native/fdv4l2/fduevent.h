/*
 * Shared by fdv4l2.c and fduevent.c: raw system calls, and the device event socket's stand-in.
 *
 * Android refuses apps the kernel's device event socket (NETLINK_KOBJECT_UEVENT, EACCES), and
 * libudev's udev_monitor_new_from_netlink() then gives no monitor, which programs use unchecked:
 * camera programs watching for new devices, and libusb, which gets no context without one, as
 * scanner backends do. A refused one becomes a routing netlink socket, which carries no device
 * events: libudev receives the routing messages it may get (a network link changing) as invalid
 * and drops them, and the monitor stays quiet.
 */
#ifndef FDUEVENT_H
#define FDUEVENT_H

#include <asm/unistd.h>
#include <linux/errno.h>
#include <linux/netlink.h>

#ifndef AF_NETLINK
#define AF_NETLINK 16
#endif

static long syscall6(long n, long a, long b, long c, long d, long e, long f)
{
#if defined(__aarch64__)
    register long x8 __asm__("x8") = n;
    register long x0 __asm__("x0") = a;
    register long x1 __asm__("x1") = b;
    register long x2 __asm__("x2") = c;
    register long x3 __asm__("x3") = d;
    register long x4 __asm__("x4") = e;
    register long x5 __asm__("x5") = f;
    __asm__ volatile("svc 0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4), "r"(x5) : "memory");
    return x0;
#elif defined(__x86_64__)
    long ret;
    register long r10 __asm__("r10") = d;
    register long r8 __asm__("r8") = e;
    register long r9 __asm__("r9") = f;
    __asm__ volatile("syscall" : "=a"(ret) : "a"(n), "D"(a), "S"(b), "d"(c), "r"(r10), "r"(r8), "r"(r9) : "rcx", "r11", "memory");
    return ret;
#else
#error "unsupported architecture"
#endif
}

/* socket(2) with the refused device event socket made a routing one: the kernel's result (-errno on failure). */
static long uevent_socket(int domain, int type, int protocol)
{
    long fd = syscall6(__NR_socket, domain, type, protocol, 0, 0, 0);
    if (fd == -EACCES && domain == AF_NETLINK && protocol == NETLINK_KOBJECT_UEVENT)
        fd = syscall6(__NR_socket, domain, type, NETLINK_ROUTE, 0, 0, 0);
    return fd;
}

#endif
