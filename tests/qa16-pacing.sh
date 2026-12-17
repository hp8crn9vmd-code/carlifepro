#!/usr/bin/env bash
# QA-16 frame pacing: real libx264 frames on an absolute schedule through the session and a loopback StreamTransport;
# delivered FPS, jitter, latency, slow and stopped head unit, key frame recovery. Needs ffmpeg with libx264.
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd -P)
cd "$root"
./project check
scratch=$(mktemp -d)
trap 'rm -rf -- "$scratch"' EXIT
source tools/targets.sh
work="$scratch/build"
mkdir "$work"
git archive HEAD | tar -xf - -C "$work"
mkdir -p "$work/$(dirname "$cache")"
cp -a --reflink=auto "$cache" "$work/$cache"
fixtures="$scratch/fixtures"
mkdir "$fixtures"
encode() { # name size frames x264 options...
    local name=$1 size=$2 frames=$3
    shift 3
    ffmpeg -nostdin -v error -f lavfi -i "testsrc2=size=$size:rate=30" -frames:v "$frames" \
        -c:v libx264 -pix_fmt yuv420p -crf 14 -sc_threshold 0 "$@" -f h264 "$fixtures/$name.h264"
}
encode base 1280x720 90 -profile:v baseline -g 30 -keyint_min 30 -bf 0
encode intra 1280x720 90 -profile:v baseline -g 1 -bf 0
(
 cd "$work"
 test_jars
 compile_engine
 cp=sdk/build/carlifepro.jar:sdk/.deps/junit-4.13.2.jar:sdk/.deps/hamcrest-core-1.3.jar
 kotlinc -jvm-target 17 -cp "$cp" tests/QA16Pacing.kt -d qa16.jar
 timeout 300s kotlin -J-Xmx512m -cp "qa16.jar:$cp" QA16PacingKt "$fixtures"
)
./project check
git diff --exit-code HEAD
