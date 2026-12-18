# QA-31 — Combined SDK

`tests/qa31-combined.sh` puts CarLifePro (this tree) and CarLinkPro in one app. CarLinkPro is read only: it is cloned from its public repository at a pinned commit (`9aaaa6f`, main after its PR 3), built from source with its own script, and its AAR digest is checked against that commit's `tools/artifacts.sha256`. Nothing is changed in CarLinkPro and nothing is published; the combined app is disposable. The CarLifePro credential is never copied out of the build (QA-36).

## Checks

1. **Duplicate classes and resources.** Every entry of both AARs is compared, nested JARs included. The only shared names allowed are the ones every AAR and JAR has (`AndroidManifest.xml`, `R.txt`, `META-INF/MANIFEST.MF`), which Gradle merges or drops. Class packages must be disjoint, and the AAR namespaces (`carlife.phone.sdk`, `carlinkpro.sdk`) must differ.
2. **Route selection.** Each SDK's accessory filter (`accepts`) gets six USB accessory identities on the JVM, through a test double of `UsbAccessory`. CarLifePro must claim only Baidu/CarLife, CarLinkPro only ICCOA/CarLink/1.0.0, and no accessory may be claimed by both. An app can therefore offer every attached accessory to both SDKs' discovery.
3. **Session isolation.** One JVM, one class path with both libraries. CarLifePro's QA-33 driver (40 projection sessions with media, touches, pause/start and reconnects) and CarLinkPro's own QA-11 suite (denial, invalid service, cancellation and retry sessions) run at the same time, twice. Both must pass, and the thread count must return to the baseline after both close.
4. **One app with both SDKs.** QA-32's consumer is built with `-Psdk=combined`: the full CarLifePro AAR, the CarLinkPro AAR and `kotlinx-coroutines-core`, which CarLinkPro's README requires. It is built as debug, release and minified release. AGP's duplicate-class check and D8/R8 run on both. The script checks the signature and the merged manifest, that CarLinkPro classes are in the dex next to CarLifePro's, and that the runtime dependencies are exactly kotlin-stdlib and kotlinx-coroutines.

## Result (local)

1. CarLifePro has 163 entries and CarLinkPro 191. They share only the three standard names. Class packages are disjoint (`carlife.phone.*`; `carlinkpro.*`, `org.aionlink.*`), and so are the namespaces.
2. Route selection: 6/6 accessories as expected; none claimed by both.
3. Isolation: two concurrent rounds, both suites passed in each (CarLife: 40 sessions and 30 reconnects; CarLink: 10/10 cases plus its matrices). Threads 6 → 6 after both closed.
4. The combined app built 4.6 MB debug, 3.9 MB release and 200 KB minified, with no duplicate class, no R8 warning and no missing class. The debug dex holds 238 CarLifePro and 135 CarLinkPro classes. The minified build keeps the combined entry class, so R8 processes both SDKs.

No defect was found in either library.

## Limitations

* Route selection runs on the JVM with a test double, not on Android's USB stack (QA-34 and QA-39).
* CarLinkPro's sessions in the isolation check are its QA-11 cases, which do not reach PLAYING. Its media path needs its own head-unit emulator, which runs only in its repository.
* The combined APK is built, not installed (QA-34).
