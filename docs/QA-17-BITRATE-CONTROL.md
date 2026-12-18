# QA-17 — Bitrate control

Four parts, all in `tests/QA17Bitrate.kt`. The criteria are fixed in the test.

| Part | What runs | Criterion |
| --- | --- | --- |
| A. Negotiation | 7 head-unit profiles (generic, Mazda 20622111, Bon-Auto, VW ID, Mobis CCNC, Honda XR-V, Pioneer RM56E8B) × 5 widths (768, 848, 1024, 1280, 1920), real `CarLifeSession` | `VideoConfig.bitrate` = min(Baidu width tier, head-unit ceiling) from an independent table; `maxBitrate` and the announced `onBitrateCeiling` match the profile |
| B. Key-frame ceilings | Mobis CCNC: 85 key frames of chosen sizes. Honda XR-V: timed key frames | Every `onBitrateCeiling` equals an independent oracle. Mobis lowers ×0.7 above 300 KiB (floor 1 Mbit/s) and raises ×1.15 after 5 key frames under 150 KiB (cap 3.84 Mbit/s). Honda cuts ×0.75 above 450 KB, at most once per second, floor 1.5 Mbit/s, never back up. A 600 KB key frame is withheld, a key frame is requested and P frames are held until a key frame that fits |
| C. Delivered bitrate | libx264 VBV encodes at each negotiated tier (1.15, 1.92, 2.56, 3.84 Mbit/s), 5 s at 30 fps, through a loopback `StreamTransport` | All frames delivered byte-exact and decodable; delivered bitrate within ±10 % of the negotiated bitrate; exactly 20 header bytes per VIDEO message (8 outer + 12 inner, nothing else) |
| D. Constrained link | 2.56 Mbit/s stream; the head unit reads at 1.28 Mbit/s for 4 s, then at full speed | Back-pressure engages; video goodput ≥ 85 % of the link; max latency ≤ 1.5 s; key frame ≤ 1.6 s after recovery; back to 30 fps; no decoder error; **no bitrate change requested** |

## Result (local)

All 43 cases passed:
- A: 35/35.
- B: 3/3. Mobis made 16 ceiling changes, from 3.84 down to 1.0 and back to 3.84 Mbit/s. Honda made 5 cuts, from 6.0 to 1.5 Mbit/s.
- C: 4/4. Delivered bitrate was +6.1 to +6.4 % over the negotiated value, which is the libx264 rate control plus parameter sets. Header overhead was 0.12–0.39 % of the payload.
- D: 1/1. Goodput was 99–100 % of the link, max latency 0.65–0.72 s, the key frame arrived 25–36 ms after recovery, and about 65 frames were refused.

No engine defect was found.

## Unavailable behaviour (recorded explicitly)

**Bandwidth-adaptive bitrate is not implemented.** The session never lowers the encoder bitrate because the link is slow. It keeps the negotiated bitrate, refuses frames and resumes at key frames. On a link at half the stream rate, the picture therefore updates in bursts (about half the frames are refused) instead of running smoothly at a lower quality. Only head-unit ceilings and the key-frame-size rules change the bitrate.

## Limitations

libx264 stands in for phone encoders, and MediaCodec rate control differs. The link is loopback only. The ceilings follow documented head-unit quirks; they were not measured on those vehicles.
