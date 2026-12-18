# QA-37 — API compatibility

`tests/qa37-api.sh` compares public JVM signatures (`javap -public`, public classes only, through `tests/qa37_api.py`) in two pairs:

* **SDK:** the released adapter-only AAR (`sdk-additions-34744ac`, SHA-256 `68629084…b6554c5`, the only published artifact) against the current adapter AAR.
* **Engine:** the engine JAR built from the pre-improvement reviewed source `dd7c6a7` against the current one. The engine has never been published.

It also checks:

* enum constants;
* the AAR layout and manifest;
* earlier consumers: the `SessionTest` suites of the release and of `dd7c6a7`, compiled and run unchanged against the current SDK.

Criteria:

* No public member removed from the SDK.
* Engine removals only as listed, with reasons, in `tests/qa37-engine-removals.txt`; a listed removal that no longer happens also fails, so the list stays exact.
* Enum constants identical.
* The adapter AAR has the same entries and manifest as the release; the full AAR adds only `libs/carlifepro.jar`.
* Earlier SDK tests compile and pass.

## Result (local)

**SDK, release → now:** 33 public classes before and after. 0 removals and 0 enum changes. 5 additions (3 when this was first run in CI, before CLP-IMP-09):

* `Output.targetBitrate` (getter, CLP-IMP-03);
* an internal setter;
* `getPlayed` on the internal `Attempt` (CLP-IMP-08);
* the internal `configureEncoder` and `avcLevel` in `CaptureKt` (CLP-IMP-09). Kotlin `internal` functions are public in bytecode.

**Engine, dd7c6a7 → now:** 108 → 111 public classes, 28 additions and 0 enum changes. There are 4 removals, all the `SessionConfig` constructor and `copy` signatures that changed when CLP-IMP-03 added `adaptiveBitrate` (default `true`). The change is source-compatible: every call still compiles. It is not binary-compatible for code compiled against the old engine JAR. No such code was released, because the engine JAR was never published.

Also added to the engine, with default bodies:

* `SessionListener.onLinkBitrate`;
* `Transport.dropQueuedVideo`, `oldestVideoAgeMs` and `linkBusy`.

The engine is compiled without `-Xjvm-default`. A `SessionListener` or `Transport` implementation compiled against the old engine must therefore be recompiled before it runs with the new one. Code compiled from source needs nothing.

**Layout:** the adapter AAR entries and manifest are identical to the release. The full AAR adds only `libs/carlifepro.jar`.

**Consumers:** `SessionTest` from the release (6 tests) and from `dd7c6a7` (6 tests) compile and pass against the current SDK. No defect was found.

## Behaviour changes

These are documented changes, not regressions:

* CLP-IMP-08: `retries` now bounds one outage, not the whole session.
* CLP-IMP-06: a touch still down gets a CANCEL on pause or close.
* CLP-IMP-07: queued video is dropped on pause, start and reset.

## Limitations

Signature-level comparison only, with no runtime dependency change to compare (the AAR declares none). It is not a check of Kotlin metadata or of Android lint API rules.
