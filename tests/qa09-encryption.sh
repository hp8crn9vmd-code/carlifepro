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
   cp=sdk/build/carlifepro.jar
 else
   ./build.sh
   cp="build/carlinkpro.jar:$(cut -c67- dependencies.sha256 | paste -sd:)"
 fi
 kotlinc -jvm-target 17 -cp "$cp" tests/QA09Encryption.kt -d qa09.jar
 timeout 60s kotlin -J-Xmx256m -cp "qa09.jar:$cp" QA09EncryptionKt
)
./project check
git diff --exit-code HEAD
