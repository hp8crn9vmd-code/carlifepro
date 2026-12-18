#!/usr/bin/env bash
# QA-36 security audit: secret scan with redacted evidence (sources and built artifacts), the released adapter AAR free
# of credentials, forbidden API audit of the library sources, SBOM and OSV advisory review.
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
)
out="$work/sdk/build"
mapfile -t files < <(git ls-files)
python3 tests/qa36_secrets.py tests/qa36-acknowledged.txt "${files[@]}" "$out/carlifepro.jar" "$out/carlifepro.aar" "$out/carlifepro-adapter.aar"
: > "$scratch/none"
python3 tests/qa36_secrets.py "$scratch/none" "$out/carlifepro-adapter.aar"
echo "QA-36 adapter AAR: no credential-like value"
# Forbidden APIs in the library: command execution, Java deserialization, custom TLS trust, reflection access
# overrides, native loading, cleartext URLs.
src=(CarLife-Phone-Lib/src/main sdk/src)
bad=0
for p in 'Runtime.getRuntime().exec' 'ProcessBuilder' 'ObjectInputStream' 'TrustManager' 'HostnameVerifier' 'setAccessible' 'System.loadLibrary' '"http://'; do
 n=$({ grep -rnF -- "$p" "${src[@]}" || true; } | wc -l) # grep exits 1 on no match; keep pipefail happy
 echo "QA-36 API audit: $p $n"
 if (( n )); then bad=1; fi
done
(( bad == 0 ))
# Protocol-mandated cryptography (CarLife V2), reported, not changed.
ecb=$({ grep -rn 'ECB' "${src[@]}" --include=*.kt || true; } | { grep -c 'getInstance\|const val' || true; })
md5=$({ grep -rn 'getInstance("MD5")' "${src[@]}" || true; } | wc -l)
rnd=$({ grep -rnw 'Random()' "${src[@]}" || true; } | { grep -vc SecureRandom || true; })
echo "QA-36 protocol crypto: $ecb ECB transformations, $md5 MD5 digest; random from SecureRandom only: $rnd other"
python3 tests/qa36_deps.py "$root" "$scratch/sbom.json"
./project check
git diff --exit-code HEAD
echo "QA-36 PASS: one acknowledged credential (blocks engine publication), adapter AAR clean, no forbidden API, SBOM complete, no advisory on a runtime component"
