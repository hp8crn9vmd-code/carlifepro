# QA-22 — OEM events

Five parts, in `tests/QA22OemEvents.kt`, through `CarLifeSession` and a loopback `StreamTransport` read by the production `FrameParser`. Frames are synthetic H.264 access units that carry a sequence number. The head unit's decoder is modelled: after every point where it (re)starts decoding, it needs SPS + PPS + IDR before anything else.

| Part | What runs | Criterion |
| --- | --- | --- |
| A. Pause and stop | 300 frames while paused; 100 video and 100 audio outputs after MD_EXIT, a head unit disconnect, and a phone close | All refused. Nothing but the pause keepalive reaches the head unit, every 2 s (USB) |
| B. Resume paths | VIDEO_ENCODER_START, GO_TO_FOREGROUND and VEHICLE_FOREGROUND after a pause; VIDEO_ENCODER_RESET while playing; VEHICLE_BACKGROUND; GO_TO_FOREGROUND before INIT | Each resume asks for a key frame, refuses P frames until it comes and sends SPS+PPS+IDR first (FOREGROUND answered for GO_TO_FOREGROUND). VEHICLE_BACKGROUND only tells the app. GO_TO_FOREGROUND before INIT is ignored |
| C. Soak | 3,000 seeded steps mixing the six events with key and P frames of random sizes | Every accept/refuse matches an exact model; every accepted frame arrives once and in order; nothing undecodable reaches the decoder |
| D. Backlog at pause | The head unit stops reading while the phone encodes, then pauses for 0, 100, 200 or 400 ms and starts again; the encoder makes key frames only on request | After PAUSE, at most the message being written still goes out. The picture is back within 1.7 s of START, SPS+PPS+IDR first, and ≥ 60 of 90 new frames get through |
| E. Congestion recovery | The head unit stops reading for 1.2 s while playing; the encoder makes key frames only on request | A new key frame arrives within 2 s of the head unit reading again |

Reverse camera and OEM display priority have no phone message: the vehicle decides them. They stay vehicle-only (QA-40).

## Result (local)

All 16 checks passed after the fix:

* A: 300/300 refused, keepalive every 2,011 ms; 3/3 stops refuse 200/200 outputs.
* B: 6/6 paths.
* C: 895 events, 827 frames accepted and 1,278 refused as modelled, 0 undecodable.
* D: 4/4 rounds, 1 message (the one being written) after PAUSE, picture back 0–2 ms after START, 90/90 new frames.
* E: new key frame 0.7–1.5 s after the link recovered.

## Defects found and fixed (CLP-IMP-07)

On the previous engine:

* Part D: 4 of 5 queued frames were still written after PAUSE. After START, the stuck frame's age made the new key frame look like a backlog, and 0 of 90 new frames got through in 3 s.
* Part E: the key frame that answered the overflow's request was refused while a new request was throttled. Nothing asked again, so the picture never came back.

[CLP-IMP-07](CLP-IMP-07.md) drops the stale queue on pause, start and reset, and asks again for a lost key frame.

## Limitations

Loopback stream transport and synthetic access units; the decoder is a model, not a head unit. The six-socket wireless transport implements the same drop but is not exercised here. No physical vehicle.
