# CLP-IMP-08 — a link that played earns a fresh retry budget

2026-12-18. This change continues the owner's authorization for engine improvements (CLP-IMP-01). It was found by QA-30.

## Change

`ProjectionSession(endpoint, listener, retries)` counted every failed attempt over the whole life of the session. With the default `retries = 2`, the third time the link dropped ended the session with `LOST`, even when the first two drops had each recovered and played again. On a long drive with a few short Wi-Fi or USB drops, projection stopped for good and the app had to start a new session itself.

The limit now counts failed attempts in a row. An attempt that reached PLAYING (handed an `Output` to the app) resets the count and the backoff, so each outage gets the full `retries` and starts again at 250 ms. Nothing else changes:

* Only `LOST` and `TIMEOUT` are retried; every other reason still ends the session at once.
* An outage still ends after `retries` failed retries in a row (`retries = 0` still never retries).
* Attempt numbers in events and diagnostics still count up across the whole session.

## Verification

* New SDK tests: `aLinkThatPlayedEarnsAFreshRetryBudget` (5 drops after playing with `retries = 1`, each recovered at the first backoff step) and `failuresInARowStillEndTheSession` (an outage still ends when its budget runs out). The 6 existing `SessionTest` tests pass unchanged.
* QA-30 failed on the previous SDK after 46 s: lane 3's session ended with `CLOSED attempt 3 LOST` after its third drop. With this change, 5 minutes and 334 faults (85 drops) all recovered.
* New baseline `109b1f116ecda14e10d12021562168e5bb963033`. The engine JAR is unchanged. The full AAR and adapter AAR were built twice with identical digests.
