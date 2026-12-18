# Sourced by ./project. Commands execute in the disposable build directory.
base=0cb12058b11ee283d24d4af422a42b97ed183a27
cache=sdk/.deps
artifact=sdk/build/carlifepro-adapter.aar

# Same compiler invocation as sdk/legacy.sh, without its credential-dependent runner.
compile_engine() {
    mkdir -p sdk/build sdk/.deps
    kotlinc -jvm-target 17 -module-name carlife_original CarLife-Phone-Lib/src/main/kotlin -d sdk/build/carlifepro.jar
}
test_jars() (
    cd sdk
    mkdir -p .deps
    for spec in junit/junit/4.13.2/junit-4.13.2 org/hamcrest/hamcrest-core/1.3/hamcrest-core-1.3; do
        file=".deps/${spec##*/}.jar"
        [[ -f $file ]] || curl -fsSL --retry 2 "https://repo.maven.apache.org/maven2/$spec.jar" -o "$file"
    done
    sha256sum -c tests.sha256
)
build_sdk() {
    compile_engine
    ./sdk/build.sh --reuse
    # Use the exact compiled SDK classes with the existing adapter-only packager.
    (cd sdk
     mkdir build/adapter
     unzip -p build/carlifepro.aar classes.jar > build/adapter/classes.jar
     python3 package.py build/adapter build/carlifepro-adapter.aar)
}
unit_tests() { compile_engine; additional_units; }
additional_units() (
    test_jars
    cd sdk
    src=../CarLife-Phone-Lib/src/test/kotlin
    cp=build/carlifepro.jar:.deps/junit-4.13.2.jar:.deps/hamcrest-core-1.3.jar
    kotlinc -jvm-target 17 -cp "$cp" -Xfriend-paths=build/carlifepro.jar "$src" \
        "$root/tests/LegacySuite.kt" -d build/legacy-tests.jar
    mapfile -t classes < <(cd "$src"; find . -name '*Test.kt' | sort | sed 's#^./##;s#\.kt$##;s#/#.#g')
    kotlin -J-Dcarlife.emulator.dir="$PWD/../CarLife-Phone-Lib/tools/headunit-emulator" \
        -cp "build/legacy-tests.jar:$cp" LegacySuiteKt "${classes[@]}"
)
integration_tests() { test_jars; ./sdk/test.sh; }
extended_tests() (cd CarLife-Phone-Lib/tools/headunit-emulator; python3 -m pytest -q -p no:cacheprovider)
release_notes() { cp -R sdk/00-START-HERE.md sdk/NOTICE sdk/licenses sdk/reports "$1/"; }
