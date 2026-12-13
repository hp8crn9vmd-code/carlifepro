#!/usr/bin/env bash
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd -P)
cd "$root"
stage=$(realpath "${1:?pass existing verified stage}")
export LC_ALL=C TZ=UTC PYTHONDONTWRITEBYTECODE=1
unset ANDROID_HOME
source tools/targets.sh
./project check
git diff --exit-code HEAD
scratch=$(mktemp -d)
trap 'rm -rf -- "$scratch"' EXIT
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
  if [[ -d CarLife-Phone-Lib ]]; then
    kotlinc sdk/src -jvm-target 17 -module-name carlifepro_android \
      -cp "sdk/.deps/api35.jar:sdk/build/carlifepro.jar" -d qa04-classes.jar
  else
    kotlinc sdk/src -jvm-target 17 -module-name carlinkpro_android \
      -cp ".deps/api35.jar:build/carlinkpro.jar:build/device.jar:.deps/kotlinx-coroutines-core-jvm-1.10.1.jar" -d qa04-classes.jar
  fi
)
if [[ -d CarLife-Phone-Lib ]]; then
  mkdir "$scratch/export"
  gh release download sdk-additions-34744ac --repo "$GITHUB_REPOSITORY" --dir "$scratch/export"
  python3 tests/qa04_artifacts.py "$root" "$work" "$stage" "$scratch/export"
else
  python3 tests/qa04_artifacts.py "$root" "$work" "$stage"
fi
./project check
git diff --exit-code HEAD
echo "QA-04 PASS: independent artifact and staging verification"
