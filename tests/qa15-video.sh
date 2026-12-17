#!/usr/bin/env bash
# QA-15 video integrity: real libx264 streams through the session and a loopback StreamTransport, compared byte for
# byte and frame by frame (FFmpeg framemd5). Needs ffmpeg with libx264.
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
encode longgop 1280x720 300 -profile:v high -g 300 -keyint_min 300 -bf 2
encode wide 1920x720 60 -profile:v baseline -g 30 -keyint_min 30 -bf 0
encode drops 1280x720 90 -profile:v baseline -g 15 -keyint_min 15 -bf 0
encode level52 1280x720 60 -profile:v baseline -level 5.2 -g 30 -keyint_min 30 -bf 0
(
 cd "$work"
 python3 tools/dependency_cache.py --offline
 compile_engine
 cp=sdk/build/carlifepro.jar:sdk/.deps/junit-4.13.2.jar:sdk/.deps/hamcrest-core-1.3.jar
 kotlinc -jvm-target 17 -cp "$cp" tests/QA15Video.kt CarLife-Phone-Lib/src/test/kotlin/carlife/phone/session/FakeHeadUnit.kt -d qa15.jar
 timeout 300s kotlin -J-Xmx512m -cp "qa15.jar:$cp" QA15VideoKt "$fixtures"
)
./project check
git diff --exit-code HEAD
