# QA-32 — Android APK build

`tests/qa32-apk.sh` builds a disposable consumer app, `tests/qa32-consumer`, against the SDK built from this tree. The app follows `docs/INTEGRATION.md`: it declares the AAR and kotlin-stdlib, adds the manifest entries the host app owns, and calls `Routes`, `SessionConfig`, `AutoDiscovery`, `ProjectionSession`, `ScreenCapture`, `Listener`, `Output`, `Touch.fit` and `diagnostics`.

The toolchain is pinned: AGP 8.7.3, Kotlin 2.1.20, Gradle 8.14.3 (SHA-256 checked), compile and target SDK 35, min SDK 29, JVM 17.

The SDK is tested in both shapes:

* **full:** the full AAR, with the engine inside;
* **adapter:** the adapter-only AAR plus the engine JAR, as two dependencies.

Each shape is built three ways: debug, release, and minified release (R8, see QA-33).

For every APK the script checks:

* the signature (`apksigner verify`);
* the merged manifest: min SDK 29, and the SDK's `android.hardware.usb.accessory` feature present and `required=false`;
* that the SDK classes are in the dex;
* that the build log has no R8 or missing-class warning.

It also checks that the release runtime classpath has exactly one external dependency, `kotlin-stdlib:2.1.20`.

The combined consumer with CarLinkPro is QA-31.

## Result (local)

| SDK | Build | APK | SDK classes in dex |
| --- | --- | --- | --- |
| full | debug | 2.83 MB | 238 |
| full | release | 2.43 MB | 238 |
| full | minified | 175 KB | renamed by R8 (184 classes in all) |
| adapter + engine JAR | debug | 2.83 MB | 238 |
| adapter + engine JAR | release | 2.43 MB | 238 |
| adapter + engine JAR | minified | 175 KB | renamed by R8 (184 classes in all) |

* All six APKs are signed.
* Each merged manifest has min SDK 29, target SDK 35 and the optional USB accessory feature, next to the app's own entries (INTERNET, foreground service, media projection service, USB attach filter).
* There was no R8 warning and no missing class.
* The only runtime dependency is `kotlin-stdlib:2.1.20` (with its `annotations:13.0`).

No defect was found.

During the local runs Maven Central sometimes answered 429 (rate limit). The script retries a Gradle run only on that answer.

## Limitations

The script builds the APKs but does not install or run them; that is QA-34. A merged manifest is checked only for the entries above.
