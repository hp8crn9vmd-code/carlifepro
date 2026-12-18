#!/usr/bin/env bash
# QA-38 release validation. Stages a release candidate of the publishable artifact, verifies checksums and
# provenance, installs it into a clean consumer, checks license notices and compiles the documented code.
# Publishes nothing: no release, tag or upload is created here (publication needs the owner's explicit approval).
# Needs ANDROID_HOME with platform 35 and build-tools 35.0.0. QA38_OUT keeps the staged candidate.
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd -P)
cd "$root"
export LC_ALL=C TZ=UTC PYTHONDONTWRITEBYTECODE=1
./project check
git diff --exit-code HEAD
: "${ANDROID_HOME:?set ANDROID_HOME}"
scratch=$(mktemp -d)
trap 'rm -rf -- "$scratch"' EXIT
source tools/targets.sh
commit=$(git rev-parse HEAD)
short=${commit:0:7}

# 1. Two clean builds from the commit; both must match the pinned digests.
for i in 1 2; do
 work="$scratch/build-$i"
 mkdir "$work"
 git archive "$commit" | tar -xf - -C "$work"
 mkdir -p "$work/$(dirname "$cache")"
 cp -a --reflink=auto "$cache" "$work/$cache"
 (cd "$work"; python3 tools/dependency_cache.py --offline; build_sdk > "$scratch/build-$i.log" 2>&1 || { cat "$scratch/build-$i.log"; exit 1; }
  sha256sum -c "$root/tools/artifacts.sha256")
done
for name in carlifepro.jar carlifepro.aar carlifepro-adapter.aar; do
 cmp "$scratch/build-1/sdk/build/$name" "$scratch/build-2/sdk/build/$name"
done
echo "QA-38 build: two clean builds of $short are identical and match tools/artifacts.sha256"

# 2. Stage the candidate. Only the adapter AAR is publishable: the engine JAR and full AAR embed the credential
# that QA-08 and QA-36 (fingerprint 54979e94c99b) block from publication.
out=${QA38_OUT:-$scratch/out}
rc="$out/CarLifePro-$short"
rm -rf "$rc"
mkdir -p "$rc/licenses"
cp "$scratch/build-1/sdk/build/carlifepro-adapter.aar" "$rc/CarLifePro-adapter-only-$short.aar"
cp sdk/NOTICE "$rc/NOTICE"
cp sdk/licenses/*.txt "$rc/licenses/"
cp docs/INTEGRATION.md "$rc/INTEGRATION.md"
python3 - "$rc" "$commit" "$base" <<'PY'
import hashlib, json, pathlib, platform, subprocess, sys
rc, commit, base = pathlib.Path(sys.argv[1]), sys.argv[2], sys.argv[3]
def sha(p): return hashlib.sha256(pathlib.Path(p).read_bytes()).hexdigest()
def version(*cmd):
    r = subprocess.run(cmd, capture_output=True, text=True)
    lines = [l for l in (r.stderr + r.stdout).splitlines() if l.strip() and "Picked up" not in l]
    return lines[0].strip()
pinned = dict(reversed(l.split()) for l in open("tools/artifacts.sha256") if l.strip())
aar = next(rc.glob("CarLifePro-adapter-only-*.aar"))
inputs = sorted(p for p in pathlib.Path("sdk/.deps").rglob("*") if p.is_file())
provenance = {
    "buildType": "carlifepro/tests/qa38-release.sh",
    "subject": [{"name": aar.name, "sha256": sha(aar), "pinned_as": "sdk/build/carlifepro-adapter.aar"}],
    "source": {"repository": "https://github.com/hp8crn9vmd-code/carlifepro", "commit": commit,
               "tree": subprocess.run(["git", "rev-parse", "HEAD^{tree}"], capture_output=True, text=True).stdout.strip(),
               "pinned_baseline": base},
    "builder": {"kotlinc": version("kotlinc", "-version"), "java": version("java", "-version"),
                "python": platform.python_version(), "os": platform.platform()},
    "materials": [{"name": str(p), "sha256": sha(p)} for p in inputs],
    "reproducibility": "two clean builds from git archive, byte-identical",
    "excluded": {"carlifepro.jar": pinned["sdk/build/carlifepro.jar"], "carlifepro.aar": pinned["sdk/build/carlifepro.aar"],
                 "reason": "embedded credential of unconfirmed authorization (QA-08, QA-36 fingerprint 54979e94c99b)"},
}
(rc / "provenance.json").write_text(json.dumps(provenance, indent=2, sort_keys=True) + "\n")
PY
cat > "$rc/README.md" <<EOF
# CarLifePro adapter-only AAR, candidate $short

Built from commit \`$commit\` of https://github.com/hp8crn9vmd-code/carlifepro by \`tests/qa38-release.sh\`.
This is a validated candidate, not a release: publication needs the owner's explicit approval.

* \`CarLifePro-adapter-only-$short.aar\`: the Android SDK (package \`carlife.phone.sdk\`). It needs a compatible,
  separately authorized engine JAR at build time and run time. The engine JAR and the full AAR are not included,
  because they embed a credential whose authorization is unconfirmed.
* \`INTEGRATION.md\`: how to integrate the SDK. \`NOTICE\` and \`licenses/\`: license notices (GPL-3.0, FT Apache-2.0).
* \`provenance.json\`: source commit, toolchain, dependency digests and the reproducibility result.
* \`SHA256SUMS\`: verify with \`sha256sum -c SHA256SUMS\`.
EOF
(cd "$rc" && find . -type f ! -name SHA256SUMS | sed 's#^\./##' | sort | xargs sha256sum > SHA256SUMS)
echo "QA-38 staged: $(cd "$rc" && find . -type f | wc -l) files in $(basename "$rc")"

# 3. Verify the staged candidate on its own.
(cd "$rc" && sha256sum -c --quiet SHA256SUMS)
python3 - "$rc" "$commit" <<'PY'
import hashlib, json, pathlib, sys, zipfile
rc, commit = pathlib.Path(sys.argv[1]), sys.argv[2]
p = json.loads((rc / "provenance.json").read_text())
pinned = dict(reversed(l.split()) for l in open("tools/artifacts.sha256") if l.strip())
s = p["subject"][0]
aar = rc / s["name"]
assert hashlib.sha256(aar.read_bytes()).hexdigest() == s["sha256"] == pinned["sdk/build/carlifepro-adapter.aar"], "subject digest"
assert p["source"]["commit"] == commit, "provenance commit"
for m in p["materials"]:
    assert hashlib.sha256(pathlib.Path(m["name"]).read_bytes()).hexdigest() == m["sha256"], m["name"]
assert p["materials"], "no materials recorded"
with zipfile.ZipFile(aar) as z:
    names = z.namelist()
    assert sorted(names) == sorted(["AndroidManifest.xml", "R.txt", "classes.jar"]), names
    manifest = z.read("AndroidManifest.xml").decode()
    assert "uses-permission" not in manifest, "the AAR asks for a permission"
    import io
    with zipfile.ZipFile(io.BytesIO(z.read("classes.jar"))) as j:
        classes = [n for n in j.namelist() if n.endswith(".class")]
assert classes and all(n.startswith("carlife/phone/sdk/") for n in classes), "engine classes in the adapter AAR"
assert not any(n.startswith(("engine", "carlife/phone/session/", "carlife/phone/protocol/")) for n in classes)
print(f"QA-38 verify: SHA256SUMS, provenance subject, commit and {len(p['materials'])} materials match; "
      f"{len(classes)} classes, all carlife.phone.sdk; no permission in the AAR manifest")
PY
: > "$scratch/none"
python3 tests/qa36_secrets.py "$scratch/none" "$rc/CarLifePro-adapter-only-$short.aar" "$rc/README.md" "$rc/provenance.json"
grep -q 'GPL' "$rc/NOTICE"
cmp LICENSE "$rc/licenses/GPL-3.0.txt"
grep -q 'Apache License' "$rc/licenses/FT-LICENSE.txt"
echo "QA-38 licenses: NOTICE names GPL-3.0; licenses/GPL-3.0.txt is the repository LICENSE; FT Apache-2.0 license and notice included"

# 4. Clean consumer installation: an empty Gradle home, the staged AAR and the consumer's own engine JAR.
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
cp "$rc/CarLifePro-adapter-only-$short.aar" "$app/app/libs/carlifepro-adapter.aar"
cp "$scratch/build-2/sdk/build/carlifepro.jar" "$app/app/libs/carlifepro.jar"
echo "sdk.dir=$ANDROID_HOME" > "$app/local.properties"
export GRADLE_USER_HOME="$scratch/gradle-user-home"
for i in 1 2 3 4; do # retry only a 429 from Maven Central
 if (cd "$app" && "$gradle_home/bin/gradle" --no-daemon --console=plain -Psdk=adapter :app:assembleDebug) > "$scratch/gradle.log" 2>&1; then break; fi
 grep -q 'status code 429' "$scratch/gradle.log" || { cat "$scratch/gradle.log"; exit 1; }
 (( i < 4 )) || { cat "$scratch/gradle.log"; exit 1; }
 sleep $((30 * i))
done
apk="$app/app/build/outputs/apk/debug/app-debug.apk"
"$ANDROID_HOME/build-tools/35.0.0/apksigner" verify "$apk"
dex=$("$ANDROID_HOME/build-tools/35.0.0/dexdump" "$apk" 2>/dev/null | sed -n "s/^  Class descriptor  : 'L\(.*\);'$/\1/p" | sort -u)
unzip -p "$rc/CarLifePro-adapter-only-$short.aar" classes.jar > "$scratch/adapter.jar"
want=$(unzip -Z1 "$scratch/adapter.jar" | sed -n 's/\.class$//p' | sort -u)
missing=$(comm -23 <(echo "$want") <(echo "$dex"))
[[ -z $missing ]] || { echo "QA-38 FAIL: staged classes missing from the APK:"; echo "$missing"; exit 1; }
echo "QA-38 clean install: empty Gradle home, staged AAR plus the consumer's engine JAR; signed debug APK holds all $(grep -c . <<<"$want") staged classes"

# 5. Documentation: relative links resolve, and the documented Kotlin compiles against the staged SDK.
python3 - <<'PY'
import pathlib, re, subprocess, sys
files = [pathlib.Path(f) for f in subprocess.run(["git", "ls-files", "*.md"], capture_output=True, text=True, check=True).stdout.split()]
bad = []
for f in files:
    for target in re.findall(r"\]\(([^)\s]+)\)", f.read_text(errors="replace")):
        if re.match(r"^[a-z]+:", target) or target.startswith("#"):
            continue
        path = (f.parent / target.split("#")[0]).resolve()
        if not path.exists():
            bad.append(f"{f}: {target}")
if bad:
    sys.exit("QA-38 FAIL: broken links\n" + "\n".join(bad))
print(f"QA-38 docs: every relative link in {len(files)} Markdown files resolves")
PY
docs="$scratch/docs"
mkdir "$docs"
python3 - "$docs/Snippets.kt" <<'PY'
import re, sys
def blocks(path):
    return re.findall(r"```kotlin\n(.*?)```", open(path).read(), re.S)
guide, readme = blocks("docs/INTEGRATION.md"), blocks("sdk/README.md")
code = [b for b in guide + readme if "dependencies {" not in b]
imports = [l for b in code for l in b.splitlines() if l.startswith("import ")]
bodies = ["\n".join(l for l in b.splitlines() if not l.startswith("import ")) for b in code]
assert len(bodies) == 4, f"expected 4 documented Kotlin snippets, found {len(bodies)}"
base = ["import android.content.Context", "import android.hardware.usb.UsbAccessory",
        "import android.hardware.usb.UsbManager", "import android.media.projection.MediaProjection",
        "import carlife.phone.protocol.DeviceInfo", "import carlife.phone.sdk.*", "import carlife.phone.session.SessionConfig"]
head = "\n".join(sorted(set(base + imports))) + "\n"
# The names the snippets assume from the surrounding app.
params = ("context: Context, identity: DeviceInfo, usbManager: UsbManager, manager: UsbManager, accessory: UsbAccessory, "
          "projection: MediaProjection, densityDpi: Int, listener: Listener, contentWidth: Int, contentHeight: Int")
helpers = "fun offer(accessory: UsbAccessory, permitted: Boolean) {}\nfun offer(target: WirelessTarget) {}\n"
out = head + helpers
out += f"fun guide({params}) {{\n{bodies[0]}\n{bodies[1]}\n}}\n"
out += bodies[2] + "\n"
out += f"fun readme({params}, routes: Routes) {{\nrun {{\n{bodies[3]}\n}}\n}}\n"
open(sys.argv[1], "w").write(out)
PY
kotlinc -jvm-target 17 -nowarn -cp "$scratch/build-1/sdk/.deps/api35.jar:$scratch/adapter.jar:$scratch/build-1/sdk/build/carlifepro.jar" \
 "$docs/Snippets.kt" -d "$docs/out" 2> "$scratch/docs.log" || { cat "$scratch/docs.log"; exit 1; }
echo "QA-38 docs: the 4 Kotlin snippets of docs/INTEGRATION.md and sdk/README.md compile against the staged SDK"

./project check
git diff --exit-code HEAD
echo "QA-38 PASS: candidate $short staged ($(cd "$rc" && find . -type f | wc -l) files); reproducible, checksums and provenance verified, no secret, licenses present, clean consumer install, docs links and code valid; nothing published"
