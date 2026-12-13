#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
project=carlifepro
mkdir -p build
deps=.deps
if [[ ${1:-} != --reuse ]]; then ./legacy.sh; fi
originals=(build/carlifepro.jar)
runtime=
api="$deps/api35.jar"
if [[ ! -f $api ]]; then
    if [[ -n ${ANDROID_HOME:-} && -f $ANDROID_HOME/platforms/android-35/android.jar ]]; then
        cp "$ANDROID_HOME/platforms/android-35/android.jar" "$api"
    else
        curl -fsSL --retry 2 https://dl.google.com/android/repository/platform-35_r02.zip -o "$deps/platform.zip"
        echo "0988cacad01b38a18a47bac14a0695f246bc76c1b06c0eeb8eb0dc825ab0c8e0  $deps/platform.zip" | sha256sum -c -
        unzip -p "$deps/platform.zip" android-35/android.jar > "$api"
    fi
fi
echo "4566663c3876e022b4fa4ced8c8697c4ab1688267f090114fd92d027b32e619b  $api" | sha256sum -c -
cp=$(IFS=:; echo "${originals[*]}")
out=$(mktemp -d build/aar.XXXXXXXX)
kotlinc src -jvm-target 17 -module-name "${project}_android" -cp "$api:$cp${runtime:+:$runtime}" -d "$out/classes.jar"
archive="$PWD/build/$project.aar"
python3 package.py "$out" "$archive" "${originals[@]}"
unzip -tq "$archive"
sha256sum "$archive"
rm -r -- "$out"
