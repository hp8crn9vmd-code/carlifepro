# QA-19 — A/V synchronization

CarLife carries no presentation timestamps that a head unit could align audio and video on: VIDEO_DATA carries whole seconds and MEDIA_DATA wall-clock milliseconds. A head unit plays what arrives, so QA-19 measures **arrival skew**. One producer emits real libx264 frames at 30 fps and 48 kHz stereo PCM in 10 ms buffers on one schedule. Every second, a "flash" (the key frame of that second) and a "tick" (an audio buffer marked by its content) leave together. The head unit timestamps both. Skew = tick arrival − flash arrival, so a positive value means the audio is late. All of this is in `tests/QA19AvSync.kt`.

| Part | What runs | Criterion |
| --- | --- | --- |
| A. Steady | Stream link (USB-like, one socket, 16 KiB buffers), 20 s | p95 \|skew\| ≤ 80 ms (roadmap lab target); \|drift\| ≤ 1 ms/s (least-squares slope); first flash and first tick ≤ 150 ms after production starts |
| B. Slow link | Stream link; the head unit reads at half the video rate in seconds 3–6, then at full speed | Skew in the slow seconds reported. Before and after (seconds 9–15): the steady criteria |
| C. Pause and resume | VIDEO_ENCODER_PAUSE + MEDIA_PAUSE for 2 s, then VIDEO_ENCODER_START + MEDIA_RESUME_PLAY; the producer clock continues | Steady criteria before and after |
| D. Reconnect | Link and session closed, a new link and session; the producer clock continues | Steady criteria in both sessions; first flash and tick ≤ 150 ms after production resumes |
| E. Wireless slow link | Part B over `WifiTransport` (six sockets, one per channel; the head unit's read rate is shared by all sockets) | Skew in the slow seconds reported. Before and after: the steady criteria |

## Result (local)

All five parts passed:
- A: p95 skew 0.0 ms, drift 0.00 ms/s. The first flash and tick arrived 5–6 ms after production started.
- B: the slow seconds showed at most 9.6 ms of skew, and no flash was refused. The stream transport has one queue for all channels, so audio and video wait together. After recovery the skew was 0.0 ms.
- C: 0.0 ms before the pause and after the resume.
- D: 0.0 ms in both sessions. After the reconnect, the first flash and tick arrived 0.6 ms after production resumed.
- E: see the exception below. Before the slow link the skew was 0.3 ms, and after recovery 0.2–0.3 ms.

## Exception (recorded, owner decision)

**On a wireless link that slows down, the sound falls behind the picture.** Measured: the audio was late by up to 1.03–1.68 s (mean +0.58 to +1.08 s), in two runs. Each channel has its own socket and queue there. The engine bounds the video backlog at 500 ms by refusing frames (CLP-IMP-02), but the audio queue only stops at 180 messages, which is about 1.8 s of 10 ms buffers. So the audio keeps all its data and plays late, while the video drops frames and stays current. The skew returns to ~0 once the link recovers.

The owner was offered three options: an opt-in limit on the audio delay, a fixed 500 ms limit for music (short gaps instead of lag), or no change. The owner chose **no change, with this documentation**. Continuous sound without gaps is kept on wireless links. On the stream (USB) transport this does not occur: there, audio and video share one queue.

## Limitations

Arrival skew is measured at the head-unit socket on loopback. Head-unit decoding, audio buffering and playback latency, which dominate real lip sync, are not covered. The wireless slow link is modelled as one read rate shared by the six sockets, not real Wi-Fi contention. No physical vehicle was used.
