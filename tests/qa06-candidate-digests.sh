#!/usr/bin/env bash
# QA-02: isolated, repeatable builds; emit hashes only, never engine binaries.
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd -P)
cd "$root"
export LC_ALL=C TZ=UTC PYTHONDONTWRITEBYTECODE=1
unset ANDROID_HOME
source tools/targets.sh
git diff --exit-code HEAD
./project check
scratch=$(mktemp -d)
trap 'rm -rf -- "$scratch"' EXIT
./project hashes > "$scratch/originals.before"
ref=$(git rev-parse HEAD)
echo "QA-02 source: $ref"
java -version
kotlinc -version
if [[ -d CarLife-Phone-Lib ]]; then
    artifacts=(sdk/build/carlifepro.jar sdk/build/carlifepro.aar sdk/build/carlifepro-adapter.aar)
else
    artifacts=(build/carlinkpro.jar build/device.jar sdk/build/carlinkpro.aar)
fi
for i in 1 2 3; do
    work="$scratch/build-$i"
    mkdir "$work"
    git archive "$ref" | tar -xf - -C "$work"
    (
        cd "$work"
        [[ ! -e $cache && ! -e sdk/build && ! -e build ]]
        if [[ $i == 1 ]]; then
            echo "Candidate build $i: verified dependency cache"
            mkdir -p "$(dirname "$cache")"
            cp -a --reflink=auto "$root/$cache" "$cache"
        else
            echo "QA-02 build $i: isolated copy of verified dependency cache"
            mkdir -p "$(dirname "$cache")"
            cp -a --reflink=auto "$scratch/build-1/$cache" "$cache"
        fi
        python3 tools/dependency_cache.py --offline
        build_sdk
        echo "6862908434307c61fb0a98b62d49a4b43802fd6bcd1f964666e3cea95b6554c5  sdk/build/carlifepro-adapter.aar" | sha256sum -c -
        sha256sum "${artifacts[@]}" > "$scratch/artifacts-$i.sha256"
        cat "$scratch/artifacts-$i.sha256"
    )
    if [[ $i != 1 ]]; then
        cmp "$scratch/artifacts-1.sha256" "$scratch/artifacts-$i.sha256"
    fi
    echo "QA-02 independent build $i passed"
done
./project hashes > "$scratch/originals.after"
cmp "$scratch/originals.before" "$scratch/originals.after"
git diff --exit-code HEAD
echo "CANDIDATE DIGESTS: 3/3 independent builds match; adapter unchanged; reviewed source unchanged"
