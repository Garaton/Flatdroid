#!/bin/sh
# Builds Flatdroid's own native libraries for one Android ABI, each by the build.sh in its folder.
#
#   build-libraries.sh <abi> <ndk dir> <output dir> [library...]
#
# abi: arm64-v8a or x86_64. library: fdsec, fdshm, fdgl, fdview, fdshare, fdframe, fdwalk or fdv4l2; all of them
# when none is named.
set -eu

[ $# -ge 3 ] || { echo "usage: $0 <abi> <ndk dir> <output dir> [library...]" >&2; exit 2; }
ABI=$1 NDK=$2 OUT=$3
shift 3
HERE=$(cd "$(dirname "$0")" && pwd)
[ $# -gt 0 ] || set -- fdsec fdshm fdgl fdview fdshare fdframe fdwalk fdv4l2

for library in "$@"; do
    "$HERE/$library/build.sh" "$ABI" "$NDK" "$OUT"
done
