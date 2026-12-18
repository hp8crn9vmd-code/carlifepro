#!/usr/bin/env bash
# QA-30 short stress: three lanes of mixed media, touches and seeded faults for 5 minutes on the loopback
# SDK route; every fault must recover, heap flat, threads and fds back to baseline; not endurance.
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
 unzip -p sdk/build/carlifepro.aar classes.jar > sdk/build/qa30-adapter.jar
 cp=sdk/build/carlifepro.jar:sdk/build/qa30-adapter.jar:sdk/.deps/android.jar
 kotlinc -jvm-target 17 -cp "$cp" tests/QA30Stress.kt -d qa30.jar
 timeout 900s kotlin -J-Xmx256m -cp "qa30.jar:$cp" carlife.phone.sdk.QA30StressKt
)
./project check
git diff --exit-code HEAD
