/*
 * Checks fdsec's filter from the inside, on an x86_64 Linux host (see fdsec/test.sh):
 *   fdsec-test none          run without fdsec: nothing below may be blocked
 *   fdsec-test base          under `fdsec`
 *   fdsec-test extra noinet  under `fdsec --extra --no-inet` (either word alone also works)
 *   fdsec-test noconnect     under `fdsec --no-connect`
 * Under a tracer (strace), the tracer's guard is checked too: signal 0 and prlimit64's read are
 * harmless either way.
 * Each system call is made with arguments that are harmless whether or not it is blocked.
 * Exits 1 if any result differs from what fdsec should give.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <string.h>
#include <signal.h>
#include <stdlib.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <unistd.h>

static int failures;

static void expect(const char *name, long result, int blocked, int err)
{
	int got = result < 0 ? errno : 0;
	int ok = blocked ? (result < 0 && got == err) : !(result < 0 && got == err);
	printf("%-20s %s (result %ld, errno %d)\n", name, ok ? "ok  " : "FAIL", result, got);
	if (!ok) failures++;
}

static long socket_result(int family)
{
	long fd = socket(family, family == AF_UNIX ? SOCK_STREAM : SOCK_DGRAM, 0);
	if (fd >= 0) close(fd);
	return fd;
}

int main(int argc, char **argv)
{
	int base = 0, extra = 0, noinet = 0, noconnect = 0;
	for (int i = 1; i < argc; i++) {
		if (!strcmp(argv[i], "base")) base = 1;
		else if (!strcmp(argv[i], "extra")) base = extra = 1;
		else if (!strcmp(argv[i], "noinet")) base = noinet = 1;
		else if (!strcmp(argv[i], "noconnect")) base = noconnect = 1;
		else if (strcmp(argv[i], "none")) { fprintf(stderr, "unknown mode %s\n", argv[i]); return 2; }
	}
	pid_t self = getpid();

	/* PEEKDATA on a process this one doesn't trace: ESRCH without the filter. */
	expect("ptrace", syscall(SYS_ptrace, 2 /* PTRACE_PEEKDATA */, 1, 0, 0), base, EPERM);
	expect("process_vm_readv", syscall(SYS_process_vm_readv, self, 0, 0, 0, 0, 0), base, EPERM);
	expect("process_vm_writev", syscall(SYS_process_vm_writev, self, 0, 0, 0, 0, 0), base, EPERM);
	expect("io_uring_setup", syscall(SYS_io_uring_setup, 0, 0), base, ENOSYS);
	expect("io_uring_enter", syscall(SYS_io_uring_enter, -1, 0, 0, 0, 0, 0), base, ENOSYS);
	expect("io_uring_register", syscall(SYS_io_uring_register, -1, 0, 0, 0), base, ENOSYS);
	expect("openat2", syscall(SYS_openat2, -1, 0, 0, 0), base, ENOSYS);
	expect("open_by_handle_at", syscall(SYS_open_by_handle_at, -1, 0, 0), base, EPERM);
	expect("name_to_handle_at", syscall(SYS_name_to_handle_at, -1, 0, 0, 0, 0), base, EPERM);
	expect("pidfd_getfd", syscall(SYS_pidfd_getfd, -1, 0, 0), base, EPERM);
	/* Without the filter these two depend on the host: bpf may be root's alone, and the kernel built without x32. */
	if (base) expect("bpf", syscall(SYS_bpf, -1, 0, 0), 1, EPERM);
	expect("perf_event_open", syscall(SYS_perf_event_open, 0, 0, -1, -1, 0), base, EPERM);
	expect("userfaultfd", syscall(SYS_userfaultfd, -1), base, EPERM);
	if (base) expect("x32 getpid", syscall(0x40000000 | SYS_getpid), 1, ENOSYS);
	/* Paths proot doesn't translate; a bad file descriptor makes them harmless (EBADF unfiltered). */
	expect("statmount", syscall(457, 0, 0, 0, 0), base, ENOSYS);
	expect("listmount", syscall(458, 0, 0, 0, 0), base, ENOSYS);
	expect("setxattrat", syscall(463, -1, "", 0, 0, 0, 0), base, ENOSYS);
	expect("getxattrat", syscall(464, -1, "", 0, 0, 0, 0), base, ENOSYS);
	expect("listxattrat", syscall(465, -1, "", 0, 0, 0), base, ENOSYS);
	expect("removexattrat", syscall(466, -1, "", 0, 0), base, ENOSYS);
	/* Paths proot doesn't translate; unfiltered they fail with something else (EBADF, EPERM, EINVAL). */
	expect("fanotify_init", syscall(SYS_fanotify_init, 0xffff, 0), base, ENOSYS);
	expect("fanotify_mark", syscall(SYS_fanotify_mark, -1, 0, 0, -1, "/"), base, ENOSYS);
	expect("quotactl", syscall(SYS_quotactl, 0, "", 0, 0), base, ENOSYS);
	expect("file_getattr", syscall(468, -1, "", 0, 0, 0), base, ENOSYS);
	expect("file_setattr", syscall(469, -1, "", 0, 0, 0), base, ENOSYS);
	/* open_tree_attr is the last one proot translates, so it stays allowed (EBADF here). */
	expect("open_tree_attr", syscall(467, -1, "", 0, 0, 0), 0, ENOSYS);
	/* This kernel has memfd, so seals stay real under the filter: a sealed memfd can't grow. */
	{
		int fd = (int)syscall(SYS_memfd_create, "fdsec-test", 2 /* MFD_ALLOW_SEALING */);
		if (fd < 0 || fcntl(fd, F_ADD_SEALS, F_SEAL_GROW) != 0 || fcntl(fd, F_GET_SEALS) != F_SEAL_GROW
		    || ftruncate(fd, 4096) != -1 || errno != EPERM) {
			printf("FAIL seals: not real on a kernel with memfd\n");
			failures++;
		}
		if (fd >= 0) close(fd);
	}
	/* The loader's executable stack: succeeds under the filter, and the stack stays not executable. */
	{
		char probe;
		unsigned long page = (unsigned long)&probe & ~4095ul;
		long result = syscall(SYS_mprotect, page, 4096, 0x01000007 /* PROT_READ | PROT_WRITE | PROT_EXEC | PROT_GROWSDOWN */);
		if (base) expect("mprotect exec stack", result, 0, 0);
		char line[512];
		int executable = 0;
		FILE *maps = fopen("/proc/self/maps", "r");
		while (maps && fgets(line, sizeof line, maps)) {
			unsigned long start, end;
			char perms[5];
			if (sscanf(line, "%lx-%lx %4s", &start, &end, perms) == 3 && start <= page && page < end) executable = perms[2] == 'x';
		}
		if (maps) fclose(maps);
		if (base && (result != 0 || executable)) {
			printf("FAIL exec stack: result %ld, executable %d\n", result, executable);
			failures++;
		}
		/* Any other protection is the kernel's: a read-only page that isn't mapped fails. */
		expect("mprotect other", syscall(SYS_mprotect, 0, 4096, 1 /* PROT_READ */), 0, 0);
	}
	expect("check rule", syscall(SYS_getpriority, 0x66647365, 0), base, ENOTRECOVERABLE);
	expect("getpriority", syscall(SYS_getpriority, 0 /* PRIO_PROCESS */, 0), 0, 0);

	expect("pidfd_open", syscall(SYS_pidfd_open, -1, 0), extra, ENOSYS);
	expect("process_madvise", syscall(SYS_process_madvise, -1, 0, 0, 0, 0), extra, ENOSYS);
	expect("kcmp", syscall(SYS_kcmp, -1, -1, -1, 0, 0), extra, ENOSYS);
	expect("keyctl", syscall(SYS_keyctl, -1, 0, 0, 0, 0), extra, ENOSYS);
	expect("add_key", syscall(SYS_add_key, 0, 0, 0, 0, 0), extra, ENOSYS);
	expect("request_key", syscall(SYS_request_key, 0, 0, 0, 0), extra, ENOSYS);

	expect("socket AF_INET", socket_result(AF_INET), noinet, EACCES);
	expect("socket AF_INET6", socket_result(AF_INET6), noinet, EACCES);
	expect("socket AF_UNIX", socket_result(AF_UNIX), 0, EACCES);
	expect("socket AF_NETLINK", socket_result(AF_NETLINK), 0, EACCES);
	/* Families outside the allowlist. A kernel without one says EAFNOSUPPORT itself, so they are
	 * only checked under the filter, where that answer can only be fdsec's. */
	if (base) {
		static const struct { const char *name; int family; } other[] = {
			{ "AF_PACKET", 17 }, { "AF_KEY", 15 }, { "AF_BLUETOOTH", 31 }, { "AF_ALG", 38 },
			{ "AF_VSOCK", 40 }, { "AF_SMC", 43 }, { "family 255", 255 },
		};
		for (unsigned i = 0; i < sizeof other / sizeof *other; i++) {
			char name[32];
			snprintf(name, sizeof name, "socket %s", other[i].name);
			expect(name, syscall(SYS_socket, other[i].family, SOCK_STREAM, 0), 1, EAFNOSUPPORT);
		}
	}
	/* A bad descriptor: EBADF when connect is allowed. */
	expect("connect", connect(-1, 0, 0), noconnect, EACCES);

	/* The tracer's guard, when traced. */
	long tracer = -1;
	FILE *status = fopen("/proc/self/status", "r");
	char line[256];
	while (status && fgets(line, sizeof line, status)) if (!strncmp(line, "TracerPid:", 10)) tracer = atol(line + 10);
	if (status) fclose(status);
	if (tracer > 0) {
		struct rlimit old;
		pid_t group = getpgid(tracer);
		expect("kill tracer", kill(tracer, 0), base, EPERM);
		expect("kill -1", kill(-1, 0), base, EPERM);
		if (group > 0) expect("kill tracer group", kill(-group, 0), base, EPERM);
		expect("tkill tracer", syscall(SYS_tkill, tracer, 0), base, EPERM);
		expect("tgkill tracer", syscall(SYS_tgkill, tracer, tracer, 0), base, EPERM);
		expect("prlimit64 tracer", syscall(SYS_prlimit64, tracer, RLIMIT_CPU, 0, &old), base, EPERM);
		expect("kill self", kill(self, 0), 0, EPERM);
		expect("kill own group", kill(0, 0), 0, EPERM);
		/* Its own session, so its group isn't the tracer's. */
		expect("own session", getsid(0) == self ? 0 : -1, 0, 0);
	}

	printf("%d failure(s)\n", failures);
	return failures != 0;
}
