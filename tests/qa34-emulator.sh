#!/usr/bin/env bash
# QA-34 Android emulator: installs the QA-32 consumer app (full SDK, debug) on a running emulator and drives it from a
# head unit on the host through `adb reverse` across a real Android lifecycle (tests/qa34/QA34Emulator.kt).
# Run inside an emulator session (CI: reactivecircus/android-emulator-runner) with ANDROID_HOME set.
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd -P)
cd "$root"
./project check
: "${ANDROID_HOME:?set ANDROID_HOME}"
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
)
curl -fsSL --retry 3 https://services.gradle.org/distributions/gradle-8.14.3-bin.zip -o "$scratch/gradle.zip"
echo "bd71102213493060956ec229d946beee57158dbd89d0e62b91bca0fa2c5f3531  $scratch/gradle.zip" | sha256sum -c
unzip -q "$scratch/gradle.zip" -d "$scratch"
app="$scratch/app"
cp -r tests/qa32-consumer "$app"
mkdir -p "$app/app/libs"
cp "$work/sdk/build/carlifepro.aar" "$app/app/libs/"
echo "sdk.dir=$ANDROID_HOME" > "$app/local.properties"
for i in 1 2 3 4; do # retry only a 429 from Maven Central
 if (cd "$app" && "$scratch/gradle-8.14.3/bin/gradle" --no-daemon --console=plain -Psdk=full :app:assembleDebug) > "$scratch/gradle.log" 2>&1; then break; fi
 grep -q 'status code 429' "$scratch/gradle.log" || { cat "$scratch/gradle.log"; exit 1; }
 (( i < 4 )) || { cat "$scratch/gradle.log"; exit 1; }
 sleep $((30 * i))
done
adb wait-for-device
adb install -r "$app/app/build/outputs/apk/debug/app-debug.apk"
kotlinc -jvm-target 17 -cp "$work/sdk/build/carlifepro.jar" tests/qa34/QA34Emulator.kt -d "$scratch/qa34.jar"
status=0
timeout 600s kotlin -cp "$scratch/qa34.jar:$work/sdk/build/carlifepro.jar" QA34EmulatorKt || status=$?
if (( status )); then
 echo "QA-34 FAIL; app log:"
 adb logcat -d -v brief | grep -E 'QA32|AndroidRuntime|carlife' | tail -80 || true
 echo "QA-34 FAIL; media and error log:"
 adb logcat -d -v brief | grep -E '^[EF]/|MediaCodec|CCodec|ACodec|OMX|Codec2|VirtualDisplay|MediaProjection' | tail -120 || true
 exit "$status"
fi
./project check
git diff --exit-code HEAD
