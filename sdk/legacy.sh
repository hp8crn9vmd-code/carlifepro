#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p build .deps
for spec in junit/junit/4.13.2/junit-4.13.2 org/hamcrest/hamcrest-core/1.3/hamcrest-core-1.3; do
    path=".deps/${spec##*/}.jar"
    [[ -f $path ]] || curl -fsSL "https://repo.maven.apache.org/maven2/$spec.jar" -o "$path"
done
sha256sum -c tests.sha256
src=../CarLife-Phone-Lib/src
kotlinc -jvm-target 17 -module-name carlife_original "$src/main/kotlin" -d build/carlifepro.jar
cp=build/carlifepro.jar:.deps/junit-4.13.2.jar:.deps/hamcrest-core-1.3.jar
kotlinc -jvm-target 17 -cp "$cp" -Xfriend-paths=build/carlifepro.jar "$src/test/kotlin" -d build/legacy-tests.jar
mapfile -t classes < <(cd "$src/test/kotlin"; find . -name '*Test.kt' | sort | sed 's#^./##;s#\.kt$##;s#/#.#g')
kotlin -J-Dcarlife.emulator.dir="$PWD/../CarLife-Phone-Lib/tools/headunit-emulator" -cp "build/legacy-tests.jar:$cp" org.junit.runner.JUnitCore "${classes[@]}"
