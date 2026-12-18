#!/usr/bin/env bash
# QA-33 R8 compatibility on the JVM: the QA-33 driver plus the engine, the SDK and kotlin-stdlib, shrunk, optimized and
# obfuscated by the pinned R8 8.7.18 with tests/qa33-rules.pro (no SDK keep rule), must behave exactly like the plain
# classes. The minified APK builds are in QA-32.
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
 echo "58366f77067207c39a17d469de7b05701d2877212a9c55201bcb0af43e59e903  sdk/.deps/r8.jar" | sha256sum -c
 klib="$(dirname "$(realpath "$(command -v kotlinc)")")/../lib"
 unzip -p sdk/build/carlifepro.aar classes.jar > sdk/build/qa33-adapter.jar
 cp=sdk/build/carlifepro.jar:sdk/build/qa33-adapter.jar
 kotlinc -jvm-target 17 -cp "$cp:sdk/.deps/api35.jar" tests/QA33Driver.kt -d qa33-driver.jar
 echo "QA-33 plain classes:"
 timeout 300s java -cp "qa33-driver.jar:$cp:$klib/kotlin-stdlib.jar:sdk/.deps/api35.jar" carlife.phone.sdk.QA33DriverKt
 java -cp sdk/.deps/r8.jar com.android.tools.r8.R8 --release --classfile --output qa33-min.jar \
  --pg-conf tests/qa33-rules.pro --pg-map-output qa33-map.txt --lib "$JAVA_HOME" --lib "$klib/annotations-13.0.jar" \
  qa33-driver.jar sdk/build/carlifepro.jar sdk/build/qa33-adapter.jar "$klib/kotlin-stdlib.jar" 2>&1 | tee qa33-r8.log
 if grep -E '^(Warning|Error)' qa33-r8.log | grep -v "Resource 'META-INF/MANIFEST.MF' already exists"; then
  echo "QA-33 FAIL: R8 warnings"; exit 1
 fi
 before=$(cat qa33-driver.jar sdk/build/carlifepro.jar sdk/build/qa33-adapter.jar "$klib/kotlin-stdlib.jar" | wc -c)
 kept=$(unzip -Z1 qa33-min.jar | grep -c '^carlife/' || true)
 echo "QA-33 R8: $before -> $(stat -c %s qa33-min.jar) bytes, $(unzip -Z1 qa33-min.jar | grep -c '\.class$') classes, $kept under carlife/ by name (only the kept entry point)"
 (( kept == 1 ))
 echo "QA-33 minified classes:"
 timeout 300s java -cp "qa33-min.jar:sdk/.deps/api35.jar" carlife.phone.sdk.QA33DriverKt
)
./project check
git diff --exit-code HEAD
echo "QA-33 PASS: R8 minified, optimized and obfuscated SDK behaves like the plain SDK without any SDK keep rule"
