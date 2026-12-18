#!/usr/bin/env bash
# QA-26 memory leak: heap after full GC at quiescent points over 400 projection cycles and a 36,000-frame session,
# against budgets declared in the test; the series is printed.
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
 build_sdk
 sha256sum -c "$root/tools/artifacts.sha256"
 unzip -p sdk/build/carlifepro.aar classes.jar > sdk/build/qa26-adapter.jar
 cp=sdk/build/carlifepro.jar:sdk/build/qa26-adapter.jar:sdk/.deps/android.jar
 kotlinc -jvm-target 17 -cp "$cp" tests/QA26Memory.kt -d qa26.jar
 timeout 900s kotlin -J-Xmx256m -cp "qa26.jar:$cp" carlife.phone.sdk.QA26MemoryKt
)
./project check
git diff --exit-code HEAD
