#!/usr/bin/env bash
# QA-31 combined SDK: CarLifePro (this tree) with CarLinkPro read-only from its pinned public commit. Checks the two
# AARs for duplicate classes and resources, route selection by accessory identity, both SDKs' session suites running
# concurrently in one JVM, and one app with both SDKs built as debug, release and minified APKs (QA-32's script).
# Nothing is published; the combined app is disposable. Needs ANDROID_HOME.
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd -P)
cd "$root"
./project check
: "${ANDROID_HOME:?set ANDROID_HOME}"
link_commit=9aaaa6f522a93894da88cc21d2211c8b5cf318cd # carlinkpro main after its PR 3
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
link="$scratch/carlinkpro"
git clone -q https://github.com/hp8crn9vmd-code/carlinkpro "$link"
git -C "$link" checkout -q "$link_commit"
for i in 1 2 3 4; do # Maven Central may answer 429; the build verifies every download by SHA-256
 if (cd "$link" && env -u ANDROID_HOME ./sdk/build.sh) > "$scratch/link.log" 2>&1; then break; fi
 grep -q 'error: 429' "$scratch/link.log" || { tail -40 "$scratch/link.log"; exit 1; }
 (( i < 4 )) || { tail -20 "$scratch/link.log"; exit 1; }
 sleep $((30 * i))
done
(cd "$link" && sha256sum -c tools/artifacts.sha256)
echo "QA-31 CarLinkPro $link_commit: SDK built from source, digest matches its pinned artifacts.sha256"
life="$work/sdk/build"
python3 - "$life/carlifepro.aar" "$link/sdk/build/carlinkpro.aar" <<'PY'
import io, sys, zipfile
def entries(aar):
    out = {}
    with zipfile.ZipFile(aar) as z:
        for n in z.namelist():
            if n.endswith(".jar"):
                with zipfile.ZipFile(io.BytesIO(z.read(n))) as j:
                    for m in j.namelist():
                        if not m.endswith("/"): out[m] = f"{n}!{m}"
            elif not n.endswith("/"): out[n] = n
    return out
a, b = entries(sys.argv[1]), entries(sys.argv[2])
both = sorted(set(a) & set(b))
# Every AAR and JAR has these; Gradle merges or drops them.
allowed = {"AndroidManifest.xml", "R.txt", "META-INF/MANIFEST.MF"}
pkgs = lambda e: sorted({k.rsplit("/", 1)[0] for k in e if k.endswith(".class")})
print(f"QA-31 entries: CarLifePro {len(a)}, CarLinkPro {len(b)}; shared names: {both}")
print(f"QA-31 class packages: CarLifePro {pkgs(a)}; CarLinkPro {pkgs(b)}")
bad = [n for n in both if n not in allowed]
if bad or set(pkgs(a)) & set(pkgs(b)):
    sys.exit(f"QA-31 FAIL: duplicate entries {bad}")
PY
for aar in "$life/carlifepro.aar" "$link/sdk/build/carlinkpro.aar"; do unzip -p "$aar" AndroidManifest.xml | grep -o 'package="[^"]*"'; done
q="$scratch/qa31"
mkdir "$q"
unzip -p "$life/carlifepro.aar" classes.jar > "$q/life-adapter.jar"
unzip -p "$link/sdk/build/carlinkpro.aar" classes.jar > "$q/link-adapter.jar"
api="$work/sdk/.deps/api35.jar"
lifecp="$life/carlifepro.jar:$q/life-adapter.jar"
linkcp="$link/build/carlinkpro.jar:$link/build/device.jar:$q/link-adapter.jar:$(cd "$link" && cut -c67- dependencies.sha256 | sed "s#^#$link/#" | paste -sd:)"
kotlinc -jvm-target 17 -cp "$api" tests/qa31/UsbAccessory.kt -d "$q/shim.jar"
kotlinc -jvm-target 17 -cp "$lifecp:$api" tests/QA33Driver.kt -d "$q/life-suite.jar"
kotlinc -jvm-target 17 -cp "$linkcp:$api" "$link/tests/QA11Debug.kt" -d "$q/link-suite.jar"
kotlinc -jvm-target 17 -cp "$q/shim.jar:$lifecp:$linkcp:$api" tests/qa31/QA31Combined.kt -d "$q/combined.jar"
timeout 600s kotlin -J-Xmx512m -cp "$q/combined.jar:$q/shim.jar:$q/life-suite.jar:$q/link-suite.jar:$lifecp:$linkcp:$api" QA31CombinedKt
QA32_SDKS=combined QA32_CARLINK_AAR="$link/sdk/build/carlinkpro.aar" bash tests/qa32-apk.sh
./project check
git diff --exit-code HEAD
echo "QA-31 PASS: no duplicate class or resource, disjoint route selection, concurrent sessions isolated, one app with both SDKs builds debug, release and minified"
