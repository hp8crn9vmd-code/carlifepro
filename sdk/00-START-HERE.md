# CarLifePro SDK additions

This export contains all 19 new files under `sdk/` from the two commits ending at `34744ac2f08e5c538a1c74c90a49c774f9ebb1d9`. Their content and executable flags are preserved. The ZIP and Git patch install the same files. Choose one. The remaining files provide this guide, checksums, reports and license notices.

**The engine is a separate dependency.** This package contains no engine source, engine binary, credential, local build cache or emulator implementation. A build requires a compatible, separately authorized engine JAR. The accompanying adapter-only AAR, if downloaded, also requires the engine at runtime.

## Install

For standalone review, unzip into an empty directory. For integration use a clean checkout at `5d4771fe8bada282811923c26fdabe65f769bbb1` or a compatible checkout without the new sdk directory. From the repository root, run one of these alternatives.

```sh
unzip -n /path/to/CarLifePro-SDK-additions-34744ac.zip
```

```sh
git apply --check /path/to/CarLifePro-SDK-additions-34744ac.patch
git apply /path/to/CarLifePro-SDK-additions-34744ac.patch
```

Verify the installed files from the directory containing `sdk/`.

```sh
sha256sum -c sdk/SHA256SUMS
```

## Build just the Android adapter

Use Linux, JDK 21, Kotlin CLI 2.1.20, Python 3.10+, unzip, and the Android API 35 platform. Supply absolute paths to the Android API JAR and a compatible engine JAR. Neither input is packaged by these commands. Run from the directory containing `sdk/`.

```sh
cd sdk
export ANDROID_JAR="$ANDROID_HOME/platforms/android-35/android.jar"
export ENGINE_JAR="/absolute/path/to/authorized-engine.jar"
test -r "$ANDROID_JAR" && test -r "$ENGINE_JAR" || exit 1
mkdir -p build/adapter
kotlinc src -jvm-target 17 -module-name carlifepro_android \
  -cp "$ANDROID_JAR:$ENGINE_JAR" -d build/adapter/classes.jar
python3 package.py build/adapter build/carlifepro-adapter.aar
unzip -Z1 build/carlifepro-adapter.aar
```

The archive should contain only `AndroidManifest.xml`, `R.txt` and `classes.jar`. Use the adapter AAR, a separately approved engine, and Kotlin stdlib 2.1.20 in the host app. Target JVM 17 and minimum Android API 29. See [the original guide](README.md) for the API, routing, consent and session lifecycle.

**Build safety.** The preserved `build.sh` and `legacy.sh` target the original full checkout. The full build embeds the supplied engine JAR, and its legacy tests include credential-dependent cases. The baseline engine contains an embedded credential of unverified authorization. Use the adapter-only commands above to avoid repackaging it. Do not publish the original full AAR or use the baseline credential without appropriate rights.

## Run the integration suite with an external engine

The three test sources are in `test/`. The receiver tests need the separate head-unit fixture at `../CarLife-Phone-Lib/tools/headunit-emulator/carlife_hu.py` relative to sdk, Python 3.10+, FFmpeg with libx264 and local TCP/UDP sockets. The test harness also needs curl, Bash, GNU coreutils, Android API 35 revision 2, JUnit 4.13.2 and Hamcrest Core 1.3. Run in the same sdk directory and shell as the build. The first run downloads hash-checked test dependencies. The command adapts the test classpath in memory and leaves the tracked test script and protocol sources unchanged.

```sh
set -euo pipefail
mkdir -p .deps
cp "$ANDROID_JAR" .deps/api35.jar
echo '4566663c3876e022b4fa4ced8c8697c4ab1688267f090114fd92d027b32e619b  .deps/api35.jar' | sha256sum -c -
for artifact in junit/junit/4.13.2/junit-4.13.2 org/hamcrest/hamcrest-core/1.3/hamcrest-core-1.3
do
  file=".deps/${artifact##*/}.jar"
  test -f "$file" || curl -fsSL "https://repo.maven.apache.org/maven2/$artifact.jar" -o "$file"
done
sha256sum -c tests.sha256
sed -e 's|build/$repo.aar|build/carlifepro-adapter.aar|' \
    -e 's|"$consumer"/libs/\*.jar|"$ENGINE_JAR"|' test.sh | bash -s
```

## Evidence and licensing

* [Export validation](reports/EXPORT.md) covers the standalone adapter and integrity checks.
* [Original SDK verification](VERIFICATION.md) preserves the initial combined-build results. [The subsequent check](reports/VERIFICATION-34744ac.md) separates 150 unchanged JVM tests from two cases run with a temporary RSA test key. The reports refer to different test runs.
* [Notices](NOTICE) identify the upstream licenses and their scope. The reference texts do not resolve permission to redistribute the engine or credentials.

The loopback receivers, test streams and simulated Android services do not establish physical USB, radio, ADB, OEM authentication or vehicle interoperability.
