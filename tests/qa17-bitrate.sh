#!/usr/bin/env bash
# QA-17 bitrate control: negotiated bitrate matrix, key-frame-driven ceilings, real encodes at each negotiated bitrate
# through a loopback StreamTransport and a constrained link. Needs ffmpeg with libx264.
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
        -c:v libx264 -pix_fmt yuv420p -sc_threshold 0 "$@" -f h264 "$fixtures/$name.h264"
}
for spec in "1150000 768x432" "1920000 1024x576" "2560000 1280x720" "3840000 1920x720"; do
    set -- $spec
    encode "tier$1" "$2" 150 -profile:v baseline -g 30 -keyint_min 30 -bf 0 -b:v "$1" -maxrate "$1" -bufsize "$1"
done
for rate in 2560000 2240000 1800000 1500000 1200000 1000000 800000 600000; do # the adaptive ladder of part E, one encoder setting per rung
    encode "ladder$rate" 1280x720 150 -profile:v baseline -g 30 -keyint_min 30 -bf 0 -b:v "$rate" -maxrate "$rate" -bufsize "$rate"
done
(
 cd "$work"
 test_jars
 compile_engine
 cp=sdk/build/carlifepro.jar:sdk/.deps/junit-4.13.2.jar:sdk/.deps/hamcrest-core-1.3.jar
 kotlinc -jvm-target 17 -cp "$cp" tests/QA17Bitrate.kt CarLife-Phone-Lib/src/test/kotlin/carlife/phone/session/FakeHeadUnit.kt -d qa17.jar
 timeout 300s kotlin -J-Xmx512m -cp "qa17.jar:$cp" QA17BitrateKt "$fixtures"
)
./project check
git diff --exit-code HEAD
