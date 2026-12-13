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
 sha256sum -c "$root/tools/artifacts.sha256"
 unzip -p sdk/build/carlifepro.aar classes.jar > sdk/build/qa11-adapter.jar
 cp=sdk/build/carlifepro.jar:sdk/build/qa11-adapter.jar:sdk/.deps/android.jar
 kotlinc -jvm-target 17 -cp "$cp" tests/QA11Debug.kt -d qa11.jar
 timeout 90s kotlin -J-Xmx256m -cp "qa11.jar:$cp" QA11DebugKt
)
./project check
git diff --exit-code HEAD
