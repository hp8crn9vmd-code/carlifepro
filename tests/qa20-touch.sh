#!/usr/bin/env bash
# QA-20 touch accuracy: engine pass-through of both touch modes over the encoded sizes, and the SDK aspect-fit
# mapping (Touch.fit) against an exact integer oracle for 10,000+ seeded coordinates in and out of bounds.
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
 python3 tools/dependency_cache.py --offline
 test_jars
 compile_engine
 kotlinc sdk/src -jvm-target 17 -module-name carlifepro_android -cp "sdk/.deps/api35.jar:sdk/build/carlifepro.jar" -d sdk-classes.jar
 cp=sdk/build/carlifepro.jar:sdk-classes.jar:sdk/.deps/api35.jar:sdk/.deps/junit-4.13.2.jar:sdk/.deps/hamcrest-core-1.3.jar
 kotlinc -jvm-target 17 -cp "$cp" tests/QA20Touch.kt CarLife-Phone-Lib/src/test/kotlin/carlife/phone/session/FakeHeadUnit.kt -d qa20.jar
 timeout 300s kotlin -J-Xmx512m -cp "qa20.jar:$cp" QA20TouchKt
)
./project check
git diff --exit-code HEAD
