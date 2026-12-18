#!/usr/bin/env bash
# QA-18 audio integrity: byte-exact PCM for every stream and sample rate through the session and a loopback
# StreamTransport; head unit packet limits and music rates, content encryption, back-pressure, pause/resume.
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
(
 cd "$work"
 test_jars
 compile_engine
 cp=sdk/build/carlifepro.jar:sdk/.deps/junit-4.13.2.jar:sdk/.deps/hamcrest-core-1.3.jar
 kotlinc -jvm-target 17 -cp "$cp" tests/QA18Audio.kt CarLife-Phone-Lib/src/test/kotlin/carlife/phone/session/FakeHeadUnit.kt -d qa18.jar
 timeout 300s kotlin -J-Xmx512m -cp "qa18.jar:$cp" QA18AudioKt
)
./project check
git diff --exit-code HEAD
