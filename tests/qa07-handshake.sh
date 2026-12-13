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
 if [[ -d CarLife-Phone-Lib ]]; then
   compile_engine
   cp=sdk/build/carlifepro.jar:sdk/.deps/junit-4.13.2.jar:sdk/.deps/hamcrest-core-1.3.jar
 else
   ./build.sh
   cp="build/carlinkpro.jar:$(cut -c67- dependencies.sha256 | paste -sd:)"
 fi
 kotlinc -jvm-target 17 -cp "$cp" tests/QA07Handshake.kt CarLife-Phone-Lib/src/test/kotlin/carlife/phone/session/FakeHeadUnit.kt -d qa07.jar
 timeout 60s kotlin -J-Xmx256m -cp "qa07.jar:$cp" QA07HandshakeKt
)
./project check
git diff --exit-code HEAD
