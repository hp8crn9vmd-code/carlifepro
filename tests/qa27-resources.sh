#!/usr/bin/env bash
# QA-27 resource leak: library threads, sockets and file descriptors before and after 150 sessions over three SDK routes
# and five endings; nothing owned may outlive a 2 s cleanup bound.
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
 unzip -p sdk/build/carlifepro.aar classes.jar > sdk/build/qa27-adapter.jar
 cp=sdk/build/carlifepro.jar:sdk/build/qa27-adapter.jar:sdk/.deps/android.jar
 kotlinc -jvm-target 17 -cp "$cp" tests/QA27Resources.kt -d qa27.jar
 timeout 900s kotlin -J-Xmx256m -cp "qa27.jar:$cp" carlife.phone.sdk.QA27ResourcesKt
)
./project check
git diff --exit-code HEAD
