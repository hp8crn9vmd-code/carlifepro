# QA-18 — Audio integrity

The CarLife audio channels (MEDIA, TTS, VR) carry 16-bit PCM only. The engine never sends AAC, so the roadmap's AAC comparison is N/A and every check is byte-exact. Five parts, all in `tests/QA18Audio.kt`, run through the real `CarLifeSession`, a loopback `StreamTransport` with 16 KiB socket buffers, and a head-unit side built on the production `FrameParser`.

| Part | What runs | Criterion |
| --- | --- | --- |
| A. Formats | MEDIA stereo at 8, 16, 22.05, 32, 44.1 and 48 kHz; TTS and VR mono at 8 and 16 kHz. 3 s each: 0.5 s silence, 1 s sine at −6 dBFS, 0.5 s full-scale square (+32767 / −32768), 1 s seeded noise. Random frame-aligned buffers of 1 to 12,000 frames, plus one 250 KiB buffer the session must split | One INIT with rate/channels/16 bit and timestamp 0. The received PCM is byte-identical. Each DATA message is ≤ 100 KiB (MEDIA) or ≤ 50 KiB (TTS, VR) and holds whole sample frames. DATA timestamps are wall-clock ms and never go back. An empty buffer sends nothing. STOP is empty, with timestamp 0 |
| B. Head-unit profiles | Mazda 20622111 (small packets), Pioneer RM56E8B, Hyundai CN7 | Mazda: every DATA message ≤ 15,000 B and the PCM is exact. Pioneer recommends 22,050 Hz and CN7 32,000 Hz (generic: none), and the PCM at those rates is exact |
| C. Content encryption | Key exchange with the head unit (RSA + AES), then MEDIA 48 kHz, TTS 16 kHz and VR 16 kHz | Every MEDIA_DATA and TTS_DATA packet decrypts on its own (AES/ECB/PKCS5) to the exact PCM, within the packet limits. VR_DATA stays plaintext, as the engine has always done. Before the key arrives, MEDIA and TTS PCM is refused |
| D. Back-pressure | The head unit stops reading. 400 MEDIA buffers, small ones and 250 KiB ones (3 messages each), then it reads again | The head unit receives exactly the concatenation of the buffers the session accepted: no part of a refused buffer |
| E. Pause and resume | MEDIA 44.1 kHz: INIT, half the PCM, MEDIA_PAUSE, MEDIA_RESUME_PLAY, the other half, STOP | Message order as sent; PAUSE and RESUME_PLAY empty with timestamp 0; exact PCM |

## Result

CI: [run 50246978835](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/50246978835) passed all five parts with the full regression (part D: 175 of 400 buffers accepted, bytes received equal to bytes accepted).

Local:

All 16 cases passed in two consecutive runs after the fix:
- A: 10/10, from 2 to 16 DATA messages per stream.
- B: 3/3. Mazda used 45 messages of at most 15,000 B.
- C: 1/1. 14 MEDIA and 4 TTS packets were encrypted, and 4 VR packets were plaintext.
- D: 1/1. 176–180 of 400 buffers were accepted (8–10 of them split), and the bytes received equalled the bytes accepted.
- E: 1/1.

## Defect found and fixed (CLP-IMP-04)

Part D failed on the previous engine. It accepted 177 buffers and refused 223, yet the head unit received 204,800 B more than the accepted buffers: the first two 100 KiB pieces of a refused 250 KiB buffer. `audioData` checked the queue before each piece, so a buffer that met a nearly full queue went out in part and then returned `false`. A caller that retries such a buffer makes the head unit play its start twice. A caller that skips it leaves a gap, and the head unit still plays a fragment. [CLP-IMP-04](CLP-IMP-04.md) queues a buffer whole or not at all.

## Limitations

Loopback link only. Playback, resampling and mixing in the head unit are not covered. The SDK capture path (AudioPlaybackCapture at the negotiated rate, 10 ms buffers) is not covered here.
