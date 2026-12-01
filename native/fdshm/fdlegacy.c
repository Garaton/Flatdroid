/*
 * fdlegacy: epoll_wait(2), poll(2) and select(2) made with the newer epoll_pwait, ppoll and
 * pselect6, for x86_64 Android 8 and later. Android's app filter traps the older calls with
 * SIGSYS (arm64 never had them), and proot answers each trap by restarting the call as its newer
 * form: several ptrace stops for a call made on every turn of an event loop, about 100 times the
 * cost of the newer call, and every thread's stops wait in the same queue. glibc and musl make
 * the older calls on x86_64 (glibc's select already uses pselect6; musl's doesn't).
 *
 * Also calls proot has no newer form for, which it answers with ENOSYS, made as their newer
 * forms: epoll_create(2) and inotify_init(2) (epoll_create1, inotify_init1: Java 8's NIO
 * selector and file watcher, so Java 8 programs fail where they start one), alarm(2)
 * (setitimer), pause(2) (ppoll, which returned at once and left a wait loop spinning), creat(2)
 * (openat) and mknod(2) (mknodat). glibc's wrappers make the older calls on x86_64, musl's for
 * pause and mknod.
 *
 * Preloaded through /etc/ld.so.preload into an app's processes, so the older calls are never
 * made. Calls glibc makes inside itself, and programs that make the system calls themselves,
 * still trap as before.
 *
 * These are not cancellation points as the C library's are: a thread cancelled while it waits
 * here is cancelled at the next one instead (verify that no app depends on it).
 *
 * No C library, like fdshm: raw system calls, so the one library loads into glibc and musl
 * programs. Only errno is the program's own (__errno_location).
 */
#include <asm/unistd.h>
#include <stddef.h>

#if !defined(__x86_64__)
#error "only x86_64 has the older calls"
#endif

/* The kernel's own layouts: the C library's headers aren't used. */
struct kernel_timespec { long tv_sec, tv_nsec; };
struct kernel_timeval { long tv_sec, tv_usec; };
struct kernel_itimerval { struct kernel_timeval it_interval, it_value; };

/* The size of the kernel's signal set, which epoll_pwait and ppoll check even without a mask. */
#define SIGSET_SIZE 8
#define MAX_ERRNO 4095
#define EFAULT 14
#define EINVAL 22
#define EOVERFLOW 75
#define AT_FDCWD (-100)
#define O_WRONLY 01
#define O_CREAT 0100
#define O_TRUNC 01000
#define ITIMER_REAL 0

extern int *__errno_location(void);

static long syscall6(long n, long a, long b, long c, long d, long e, long f)
{
    long ret;
    register long r10 __asm__("r10") = d;
    register long r8 __asm__("r8") = e;
    register long r9 __asm__("r9") = f;
    __asm__ volatile("syscall" : "=a"(ret) : "a"(n), "D"(a), "S"(b), "d"(c), "r"(r10), "r"(r8), "r"(r9)
                     : "rcx", "r11", "memory");
    return ret;
}

static int result(long ret)
{
    if (ret < 0 && ret >= -MAX_ERRNO) {
        *__errno_location() = (int)-ret;
        return -1;
    }
    return (int)ret;
}

__attribute__((visibility("default"))) int epoll_wait(int epfd, void *events, int maxevents, int timeout)
{
    return result(syscall6(__NR_epoll_pwait, epfd, (long)events, maxevents, timeout, 0, SIGSET_SIZE));
}

/* The size only has to be positive, as Linux's epoll_create checks. */
__attribute__((visibility("default"))) int epoll_create(int size)
{
    return result(size <= 0 ? -EINVAL : syscall6(__NR_epoll_create1, 0, 0, 0, 0, 0, 0));
}

__attribute__((visibility("default"))) int inotify_init(void)
{
    return result(syscall6(__NR_inotify_init1, 0, 0, 0, 0, 0, 0));
}

/* The seconds left of the previous alarm, rounded as Linux's alarm does: never 0 while one is pending. */
__attribute__((visibility("default"))) unsigned int alarm(unsigned int seconds)
{
    struct kernel_itimerval set = { { 0, 0 }, { (long)seconds, 0 } }, old = { { 0, 0 }, { 0, 0 } };
    if (syscall6(__NR_setitimer, ITIMER_REAL, (long)&set, (long)&old, 0, 0, 0) < 0)
        return 0;
    unsigned int left = (unsigned int)old.it_value.tv_sec;
    if ((left == 0 && old.it_value.tv_usec) || old.it_value.tv_usec >= 500000)
        left++;
    return left;
}

/* Waits for a signal: ppoll with nothing to watch and no time limit. */
__attribute__((visibility("default"))) int pause(void)
{
    return result(syscall6(__NR_ppoll, 0, 0, 0, 0, SIGSET_SIZE, 0));
}

__attribute__((visibility("default"))) int creat(const char *path, unsigned int mode)
{
    return result(syscall6(__NR_openat, AT_FDCWD, (long)path, O_WRONLY | O_CREAT | O_TRUNC, mode, 0, 0));
}

/* creat with 64-bit offsets: the same call on x86_64. */
__attribute__((visibility("default"))) int creat64(const char *path, unsigned int mode)
{
    return creat(path, mode);
}

/* The kernel takes a 32-bit device number, as glibc's mknodat checks. */
__attribute__((visibility("default"))) int mknod(const char *path, unsigned int mode, unsigned long dev)
{
    if ((unsigned int)dev != dev)
        return result(-EOVERFLOW);
    return result(syscall6(__NR_mknodat, AT_FDCWD, (long)path, mode, (long)(unsigned int)dev, 0, 0));
}

/* A negative timeout waits for ever, as poll's does. */
__attribute__((visibility("default"))) int poll(void *fds, unsigned long nfds, int timeout)
{
    struct kernel_timespec ts = { timeout / 1000, (long)(timeout % 1000) * 1000000 };
    return result(syscall6(__NR_ppoll, (long)fds, (long)nfds, timeout < 0 ? 0 : (long)&ts, 0, SIGSET_SIZE, 0));
}

/* The timeout is set to the time left, as Linux's select does. */
__attribute__((visibility("default"))) int select(int nfds, void *readfds, void *writefds, void *exceptfds,
                                                  struct kernel_timeval *timeout)
{
    struct kernel_timespec ts = { 0, 0 };
    if (timeout) {
        ts.tv_sec = timeout->tv_sec + timeout->tv_usec / 1000000;
        ts.tv_nsec = (timeout->tv_usec % 1000000) * 1000;
    }
    long ret = syscall6(__NR_pselect6, nfds, (long)readfds, (long)writefds, (long)exceptfds,
                        timeout ? (long)&ts : 0, 0);
    if (timeout && ret != -EFAULT) {
        timeout->tv_sec = ts.tv_sec;
        timeout->tv_usec = ts.tv_nsec / 1000;
    }
    return result(ret);
}
