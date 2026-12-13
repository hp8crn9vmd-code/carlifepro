#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
repo=carlifepro
if [[ $repo == carlinkpro ]]; then
    deps=../.deps
    lock=../integration/robolectric.lock
    runtime="$deps/kotlinx-coroutines-core-jvm-1.10.1.jar"
    (cd ..; sha256sum -c dependencies.sha256 --quiet)
else
    deps=.deps
    lock=robolectric.lock
    runtime=""
    sha256sum -c tests.sha256 --quiet
fi
fetch() {
    if [[ ! -f $2 ]]; then curl -fsSL --retry 2 "$1" -o "$2.tmp"; mv "$2.tmp" "$2"; fi
    echo "$3  $2" | sha256sum --check --quiet
}
mkdir -p "$deps/robo"
fetch https://dl.google.com/dl/android/maven2/com/android/tools/r8/8.7.18/r8-8.7.18.jar "$deps/r8.jar" 58366f77067207c39a17d469de7b05701d2877212a9c55201bcb0af43e59e903
fetch https://repo.maven.apache.org/maven2/org/robolectric/android-all/15-robolectric-12650502/android-all-15-robolectric-12650502.jar "$deps/android.jar" 6c0670454f6fcee9f1b17aa393e81d71bf26e7e6ae7c5777ed3924b062191d5b
ln -sf ../android.jar "$deps/robo/android-all-15-robolectric-12650502.jar"
robo=""
while read -r hash url; do
    file="$deps/robo/${url##*/}"
    fetch "$url" "$file" "$hash"
    if [[ $file == *.aar ]]; then
        unzip -p "$file" classes.jar > "$file.jar"
        file="$file.jar"
    fi
    robo="$robo:$file"
done < "$lock"
klib="$(dirname "$(realpath "$(command -v kotlinc)")")/../lib"
unzip -qo "build/$repo.aar" -d build/consumer
packages=(build/consumer/classes.jar build/consumer/libs/*.jar "$klib/kotlin-stdlib.jar")
if [[ -n $runtime ]]; then packages+=("$runtime"); fi
java -cp "$deps/r8.jar" com.android.tools.r8.D8 --release --min-api 29 --lib "$deps/api35.jar" \
    --output build/dex.zip "${packages[@]}"
unzip -tq build/dex.zip
cp=$(IFS=:; echo "${packages[*]}")
cp="$cp:$deps/junit-4.13.2.jar:$deps/hamcrest-core-1.3.jar:$deps/android.jar:$klib/kotlin-reflect.jar$robo"
kotlinc test -jvm-target 17 -cp "$cp" -Xfriend-paths=build/consumer/classes.jar -d build/sdk-tests.jar
java --add-opens=java.base/java.io=ALL-UNNAMED -Drobolectric.offline=true -Drobolectric.usePreinstrumentedJars=false \
    -Drobolectric.dependency.dir="$PWD/$deps/robo" -cp "build/sdk-tests.jar:$cp" \
    org.junit.runner.JUnitCore carlife.phone.sdk.SessionTest carlife.phone.sdk.AndroidTest carlife.phone.sdk.ReceiverTest
