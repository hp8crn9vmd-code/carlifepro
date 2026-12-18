#!/usr/bin/env bash
# QA-37 API compatibility: public JVM signatures of the SDK against the released adapter-only AAR
# (sdk-additions-34744ac) and of the engine against the pre-improvement source dd7c6a7; enum constants unchanged;
# AAR layout and manifest unchanged; earlier SDK tests compile and pass on the current SDK. Needs GH_TOKEN.
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd -P)
cd "$root"
./project check
scratch=$(mktemp -d)
trap 'rm -rf -- "$scratch"' EXIT
source tools/targets.sh
build() { # $1 ref, $2 dir
 mkdir "$2"
 git archive "$1" | tar -xf - -C "$2"
 mkdir -p "$2/$(dirname "$cache")"
 cp -a --reflink=auto "$cache" "$2/$cache"
 (cd "$2"; root="$2"; python3 tools/dependency_cache.py --offline; build_sdk)
}
build HEAD "$scratch/new"
(cd "$scratch/new"; sha256sum -c "$root/tools/artifacts.sha256")
build dd7c6a718fe206ea28fa9670f09842dbed654a48 "$scratch/old"
gh release download sdk-additions-34744ac --repo "$GITHUB_REPOSITORY" --pattern 'CarLifePro-adapter-only-34744ac.aar' --dir "$scratch/rel"
rel="$scratch/rel/CarLifePro-adapter-only-34744ac.aar"
echo "6862908434307c61fb0a98b62d49a4b43802fd6bcd1f964666e3cea95b6554c5  $rel" | sha256sum -c
classes() { mkdir -p "$2"; unzip -p "$1" classes.jar > "$2.jar"; (cd "$2" && unzip -qo "$2.jar"); }
x="$scratch/x"
classes "$rel" "$x/rel"
classes "$scratch/new/sdk/build/carlifepro-adapter.aar" "$x/adapter"
mkdir -p "$x/eo" "$x/en"
(cd "$x/eo" && unzip -qo "$scratch/old/sdk/build/carlifepro.jar")
(cd "$x/en" && unzip -qo "$scratch/new/sdk/build/carlifepro.jar")
python3 tests/qa37_api.py "$x/rel" "$x/adapter" "SDK (release 34744ac -> HEAD)"
python3 tests/qa37_api.py "$x/eo" "$x/en" "engine (dd7c6a7 -> HEAD)" tests/qa37-engine-removals.txt
# Layout and manifest: the adapter AAR holds the same entries as the release; the full AAR adds only the engine JAR.
diff <(unzip -Z1 "$rel" | sort) <(unzip -Z1 "$scratch/new/sdk/build/carlifepro-adapter.aar" | sort)
diff <({ unzip -Z1 "$rel"; echo libs/carlifepro.jar; } | sort) <(unzip -Z1 "$scratch/new/sdk/build/carlifepro.aar" | sort)
for aar in carlifepro-adapter.aar carlifepro.aar; do
 cmp <(unzip -p "$rel" AndroidManifest.xml) <(unzip -p "$scratch/new/sdk/build/$aar" AndroidManifest.xml)
done
echo "QA-37 layout: adapter AAR entries and manifest identical to the release; full AAR adds only libs/carlifepro.jar"
# Earlier consumers: the SDK session tests of the release and of dd7c6a7, compiled and run against the current SDK.
cp="$x/adapter.jar:$scratch/new/sdk/build/carlifepro.jar:$scratch/new/sdk/.deps/junit-4.13.2.jar:$scratch/new/sdk/.deps/hamcrest-core-1.3.jar:$scratch/new/sdk/.deps/api35.jar"
printf 'package carlife.phone.sdk\nimport carlife.phone.protocol.*\nimport carlife.phone.session.*\ninternal fun routes() = Routes(SessionConfig(DeviceInfo(brand = "test", model = "simulator", sdk = "35", sdkInt = 35)))\n' > "$scratch/R.kt"
for ref in 34744ac dd7c6a718fe206ea28fa9670f09842dbed654a48; do
 git show "$ref:sdk/test/SessionTest.kt" > "$scratch/S.kt"
 kotlinc -jvm-target 17 -cp "$cp" -Xfriend-paths="$x/adapter.jar" "$scratch/S.kt" "$scratch/R.kt" -d "$scratch/t.jar"
 java -cp "$scratch/t.jar:$cp:$(dirname "$(realpath "$(command -v kotlinc)")")/../lib/kotlin-stdlib.jar" org.junit.runner.JUnitCore carlife.phone.sdk.SessionTest | tee "$scratch/out"
 grep -q '^OK (' "$scratch/out"
 echo "QA-37 consumer: SessionTest from ${ref:0:7} compiles and passes on the current SDK"
 rm -f "$scratch/t.jar"
done
./project check
git diff --exit-code HEAD
echo "QA-37 PASS: SDK public API additive only against the release; enum constants unchanged; engine removals only the 4 documented SessionConfig signatures (source-compatible); AAR layout and manifest unchanged; earlier SDK tests pass"
