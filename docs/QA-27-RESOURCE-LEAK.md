# QA-27 — Resource leak

`tests/QA27Resources.kt` counts what the library owns before and after sessions through the public SDK routes:

* USB debugging: one TCP stream.
* Wireless to a known peer: six sockets and the TCP6 listener.
* Wireless on a LAN with the hotspot beacon: the six sockets plus the beacon's UDP sockets and threads.

Each route is run with five endings, 10 cycles each, for 150 cycles in all:

* a normal session closed by the app;
* MD_EXIT from the head unit;
* the head unit dropping the link;
* no greeting (setup deadline);
* the app cancelling during setup (for wireless, while nobody has connected).

Criteria:

* Every session ends with the expected reason: CANCELLED, DISCONNECTED, LOST or TIMEOUT.
* Within 2 s of each end, no thread the library owns (`carlife-*`, `tcp6-*`, `carlifepro-*`) is alive.
* At the end, open file descriptors (sockets included) and live threads are no higher than the baseline taken after warm-up.

## Result (local)

150/150 cycles in about 36 s:

* Baseline: 12 file descriptors and 6 threads. After all cycles: 12 and 6.
* No library thread was left 2 s after any cycle.
* While playing:
  * the stream route ran 4 library threads and up to 14 file descriptors;
  * each wireless route ran 21 threads (reader and writer per channel, seven accept loops, session, SDK) and up to 31 file descriptors.

  So the check counted real resources each time.

No defect was found.

## Limitations

* Desktop JVM on loopback only.
* Android MediaCodec, VirtualDisplay, AudioRecord and USB accessory descriptors are not exercised, because `ScreenCapture` needs a device (QA-34).
* The USB route uses the same stream transport that is tested here.
