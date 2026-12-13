#!/usr/bin/env bash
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
 cp=sdk/build/carlifepro.jar
 kotlinc -jvm-target 17 -cp "$cp" tests/QA10Usb.kt -d qa10.jar
 timeout 60s kotlin -J-Xmx256m -cp "qa10.jar:$cp" QA10UsbKt
 cp tests/qa10-android-runner.sh sdk/qa10-android-runner.sh
 bash sdk/qa10-android-runner.sh
)
./project check
git diff --exit-code HEAD
