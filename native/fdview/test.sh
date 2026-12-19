#!/bin/sh
# Checks scroll.h (fdview's scroll measuring sums): scroll-test.c built with the host's cc and run;
# with an NDK directory, also built for arm64 and run on the phone adb reaches (ADB from the
# environment), which checks the NEON search. With --sanitize, the host run is also built with
# AddressSanitizer and UndefinedBehaviorSanitizer (needs gcc with libasan and libubsan).
#
#   fdview/test.sh [--sanitize] [ndk dir]
set -eu

SANITIZE=0
[ "${1:-}" = --sanitize ] && { SANITIZE=1; shift; }

HERE=$(cd "$(dirname "$0")" && pwd)
ADB=${ADB:-adb}
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

cc -O2 -Wall -Wextra -Werror -o "$WORK/scroll-test" "$HERE/scroll-test.c"
echo "== host"
"$WORK/scroll-test"
if [ $SANITIZE -eq 1 ]; then
    echo "== host, AddressSanitizer and UndefinedBehaviorSanitizer"
    cc -O1 -g -fno-omit-frame-pointer -fsanitize=address,undefined -fno-sanitize-recover=all -Wall -Wextra -Werror \
        -o "$WORK/scroll-test-san" "$HERE/scroll-test.c"
    "$WORK/scroll-test-san"
fi
[ $# -ge 1 ] || exit 0
echo "== arm64 (adb)"
"$1/toolchains/llvm/prebuilt/linux-x86_64/bin/clang" --target=aarch64-linux-android29 -O2 -Wall -Wextra -Werror \
    -o "$WORK/scroll-test-arm64" "$HERE/scroll-test.c"
$ADB push "$WORK/scroll-test-arm64" /data/local/tmp/scroll-test >/dev/null
$ADB shell 'cd /data/local/tmp && ./scroll-test; s=$?; rm -f scroll-test; exit $s'
