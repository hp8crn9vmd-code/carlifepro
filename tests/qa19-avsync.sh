#!/usr/bin/env bash
# QA-19 A/V synchronization: real libx264 frames and 10 ms PCM buffers on one schedule through the session; arrival
# skew of a flash and a tick each second over stream and wireless (six-socket) loopback links. Needs ffmpeg with libx264.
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
ffmpeg -nostdin -v error -f lavfi -i "testsrc2=size=1280x720:rate=30" -frames:v 90 \
    -c:v libx264 -pix_fmt yuv420p -crf 14 -sc_threshold 0 -profile:v baseline -g 30 -keyint_min 30 -bf 0 \
    -f h264 "$fixtures/base.h264"
(
 cd "$work"
 test_jars
 compile_engine
 cp=sdk/build/carlifepro.jar:sdk/.deps/junit-4.13.2.jar:sdk/.deps/hamcrest-core-1.3.jar
 kotlinc -jvm-target 17 -cp "$cp" tests/QA19AvSync.kt CarLife-Phone-Lib/src/test/kotlin/carlife/phone/session/FakeHeadUnit.kt -d qa19.jar
 timeout 300s kotlin -J-Xmx512m -cp "qa19.jar:$cp" QA19AvSyncKt "$fixtures"
)
./project check
git diff --exit-code HEAD
