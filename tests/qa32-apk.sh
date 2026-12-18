#!/usr/bin/env bash
# QA-32 Android APK build: a disposable consumer app (tests/qa32-consumer) built with pinned AGP 8.7.3, Kotlin 2.1.20
# and Gradle 8.14.3 against the SDK built from this tree: the full AAR, then the adapter-only AAR with the engine JAR;
# debug, release and minified release (R8, QA-33). Checks manifests, dex contents, signatures and dependencies.
# Needs ANDROID_HOME with platform 35 and build-tools 35.0.0.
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
gradle_home="${QA32_GRADLE:-}"
if [[ -z $gradle_home ]]; then
 curl -fsSL --retry 3 https://services.gradle.org/distributions/gradle-8.14.3-bin.zip -o "$scratch/gradle.zip"
 echo "bd71102213493060956ec229d946beee57158dbd89d0e62b91bca0fa2c5f3531  $scratch/gradle.zip" | sha256sum -c
 unzip -q "$scratch/gradle.zip" -d "$scratch"
 gradle_home="$scratch/gradle-8.14.3"
fi
app="$scratch/app"
cp -r tests/qa32-consumer "$app"
mkdir -p "$app/app/libs"
cp "$work/sdk/build/carlifepro.aar" "$work/sdk/build/carlifepro-adapter.aar" "$work/sdk/build/carlifepro.jar" "$app/app/libs/"
# QA-31 reuses this script for the combined app: QA32_SDKS=combined QA32_CARLINK_AAR=<verified carlinkpro.aar>
sdks=${QA32_SDKS:-full adapter}
if [[ $sdks == *combined* ]]; then cp "${QA32_CARLINK_AAR:?}" "$app/app/libs/carlinkpro.aar"; fi
echo "sdk.dir=$ANDROID_HOME" > "$app/local.properties"
bt="$ANDROID_HOME/build-tools/35.0.0"
if [[ ! -x $bt/aapt2 || ! -f $ANDROID_HOME/platforms/android-35/android.jar ]]; then
 yes | "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" "platforms;android-35" "build-tools;35.0.0" > /dev/null
fi
gradle() { # retries only on a 429 from Maven Central
 for i in 1 2 3 4; do
  if (cd "$app" && "$gradle_home/bin/gradle" --no-daemon --console=plain "$@") > "$scratch/gradle.log" 2>&1; then return 0; fi
  grep -q 'status code 429' "$scratch/gradle.log" || { cat "$scratch/gradle.log"; return 1; }
  sleep $((30 * i))
 done
 cat "$scratch/gradle.log"; return 1
}
for sdk in $sdks; do
 for kind in debug release minified; do
  case $kind in
   debug) gradle -Psdk=$sdk :app:clean :app:assembleDebug; apk="$app/app/build/outputs/apk/debug/app-debug.apk" ;;
   release) gradle -Psdk=$sdk :app:clean :app:assembleRelease; apk="$app/app/build/outputs/apk/release/app-release.apk" ;;
   minified) gradle -Psdk=$sdk -Pminify=true :app:clean :app:assembleRelease; apk="$app/app/build/outputs/apk/release/app-release.apk" ;;
  esac
  if grep -Ei 'missing class|warning: .*r8|R8: ' "$scratch/gradle.log"; then echo "QA-32 FAIL: R8 or build warnings ($sdk $kind)"; exit 1; fi
  "$bt/apksigner" verify "$apk"
  manifest=$("$bt/aapt2" dump xmltree --file AndroidManifest.xml "$apk")
  # no grep -q on a pipe: with pipefail an early exit of grep fails the producer
  grep -q 'minSdkVersion(0x0101020c)=29' <<<"$manifest"
  grep -A2 'uses-feature' <<<"$manifest" | grep -q 'usb.accessory'
  grep -A3 'uses-feature' <<<"$manifest" | grep -q 'required(0x0101028e)=false'
  dex=$("$bt/dexdump" "$apk" 2>/dev/null | grep -c "Class descriptor  : 'Lcarlife/phone/" || true)
  size=$(stat -c %s "$apk")
  echo "QA-32 $sdk $kind: $size bytes, $dex carlife classes in dex, signed, minSdk 29, usb.accessory optional"
  if [[ $sdk == combined && $kind != minified ]]; then
   link=$("$bt/dexdump" "$apk" 2>/dev/null | grep -c "Class descriptor  : 'Lcarlinkpro/" || true)
   echo "QA-31 combined $kind: $link carlinkpro classes next to $dex carlife classes"
   (( link > 100 ))
  fi
  if [[ $kind != minified ]]; then (( dex > 200 ))
  else # renamed by R8: the SDK code is still there under short names, reached from the kept activity
   classes=$("$bt/dexdump" "$apk" 2>/dev/null | grep "Class descriptor" || true)
   all=$(grep -c . <<<"$classes")
   grep -q "'Ldemo/consumer/MainActivity;'" <<<"$classes"
   echo "QA-32 $sdk minified: $all classes in dex after R8"
   (( all > 50 ))
  fi
 done
 deps=$(gradle -Psdk=$sdk :app:dependencies --configuration releaseRuntimeClasspath && grep -E '^[+\\]---' "$scratch/gradle.log" | sed 's/ (.*//' | sort -u | tr '\n' ' ')
 echo "QA-32 $sdk runtime dependencies: $deps"
 [[ $deps == *"org.jetbrains.kotlin:kotlin-stdlib:2.1.20"* ]]
 if [[ $sdk == combined ]]; then # CarLinkPro needs kotlinx-coroutines (its README); nothing else
  [[ $deps == *"kotlinx-coroutines-core:1.10.1"* && $(grep -cE '^[+\\]---' "$scratch/gradle.log") == 2 ]]
 else
  [[ $(grep -cE '^[+\\]---' "$scratch/gradle.log") == 1 ]]
 fi
done
./project check
git diff --exit-code HEAD
echo "QA-32 PASS: full and adapter-only SDK each build into debug, release and minified release APKs with no R8 warning; manifests merged as declared; only kotlin-stdlib as a runtime dependency"
