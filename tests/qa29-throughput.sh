#!/usr/bin/env bash
# QA-29 throughput benchmark: in-memory and loopback video/audio bytes/s, frames/s, CPU and RSS against a raw
# reference socket, two runs compared; not physical throughput.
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
 kotlinc -jvm-target 17 -cp sdk/build/carlifepro.jar tests/QA29Throughput.kt -d qa29.jar
 timeout 900s kotlin -J-Xmx512m -cp qa29.jar:sdk/build/carlifepro.jar QA29ThroughputKt
)
./project check
git diff --exit-code HEAD
