#!/usr/bin/env bash
# QA-28 latency benchmark: connect, handshake, first frame, frame, touch and reconnect P50/P95/P99 on the loopback
# SDK route, two repeated runs compared; not physical latency.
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
 unzip -p sdk/build/carlifepro.aar classes.jar > sdk/build/qa28-adapter.jar
 cp=sdk/build/carlifepro.jar:sdk/build/qa28-adapter.jar:sdk/.deps/android.jar
 kotlinc -jvm-target 17 -cp "$cp" tests/QA28Latency.kt -d qa28.jar
 timeout 900s kotlin -J-Xmx256m -cp "qa28.jar:$cp" carlife.phone.sdk.QA28LatencyKt
)
./project check
git diff --exit-code HEAD
