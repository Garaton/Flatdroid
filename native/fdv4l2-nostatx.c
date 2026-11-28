/*
 * Runs a command with statx(2) answering ENOSYS, as kernels before 4.11 do, for test-fdv4l2.sh.
 * Needs libseccomp.
 *
 *   fdv4l2-nostatx <program> [arguments]
 */
#include <errno.h>
#include <seccomp.h>
#include <stdio.h>
#include <unistd.h>

int main(int argc, char **argv)
{
    if (argc < 2) { fprintf(stderr, "usage: %s <program> [arguments]\n", argv[0]); return 2; }
    scmp_filter_ctx c = seccomp_init(SCMP_ACT_ALLOW);
    if (!c || seccomp_rule_add(c, SCMP_ACT_ERRNO(ENOSYS), SCMP_SYS(statx), 0) || seccomp_load(c)) {
        perror("seccomp");
        return 1;
    }
    execv(argv[1], argv + 1);
    perror("exec");
    return 1;
}
