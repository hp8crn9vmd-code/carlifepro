#!/usr/bin/env bash
# QA-22 OEM events: pause, stop, resume paths, a seeded soak against an exact model, pause and resume with a backlog, congestion recovery.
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
 kotlinc -jvm-target 17 -cp "$cp" tests/QA22OemEvents.kt CarLife-Phone-Lib/src/test/kotlin/carlife/phone/session/FakeHeadUnit.kt -d qa22.jar
 timeout 300s kotlin -J-Xmx512m -cp "qa22.jar:$cp" QA22OemEventsKt
)
./project check
git diff --exit-code HEAD
