#!/usr/bin/env bash
# QA-23 session recovery: 1,000 seeded reconnect cycles through the SDK endpoint on all four routes; recoverable
# failures retried with the right reason, terminal results never retried, no stale output handles, transports closed.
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
 unzip -p sdk/build/carlifepro.aar classes.jar > sdk/build/qa23-adapter.jar
 cp=sdk/build/carlifepro.jar:sdk/build/qa23-adapter.jar:sdk/.deps/android.jar:sdk/.deps/junit-4.13.2.jar:sdk/.deps/hamcrest-core-1.3.jar
 kotlinc -jvm-target 17 -cp "$cp" -Xfriend-paths=sdk/build/qa23-adapter.jar tests/QA23Recovery.kt CarLife-Phone-Lib/src/test/kotlin/carlife/phone/session/FakeHeadUnit.kt -d qa23.jar
 timeout 900s kotlin -J-Xmx512m -cp "qa23.jar:$cp" carlife.phone.sdk.QA23RecoveryKt
)
./project check
git diff --exit-code HEAD
