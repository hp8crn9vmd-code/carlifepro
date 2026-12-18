# QA-21 — Multi-touch and keys

Four parts, in `tests/QA21MultiTouch.kt`, through `CarLifeSession` and a loopback `StreamTransport`. The app's view of the touches is modelled with Android `MotionEvent` semantics and at most two pointers (ids 0 and 1, as the SDK assigns them). Raw action 3 is CANCEL. In gesture messages, 3 is a click, a complete tap.

| Part | What runs | Criterion |
| --- | --- | --- |
| A. Ordering | 3,000 seeded events interleaved on the TOUCH channel: TOUCH_ACTION (all actions, with and without a second finger), gesture messages and hard keys | The listener receives exactly the events sent, in the order sent |
| B. Gestures | Tap, drag (20 moves), two-finger pinch, first finger lifting first, cancel, and the gesture-message forms (begin/move/up, single/double/long click, two fingers with OTHERPOINTER_UP, first finger up with POINTER_UP) | Only valid transitions (no MOVE without a finger, no second DOWN…). No pointer down at the end of each gesture |
| C. Interrupted gestures | Two fingers down, then: the head unit pauses the video; the head unit disconnects; the phone closes the session | No pointer left down in the app |
| D. Hard keys | Every key code 0x01–0x31 | Delivered as itself and in order. Rotary keys give +1/−1. Android equivalents match an independent table of the documented mapping (volume, HOME and source keys are left to the head unit) |

## Result (local)

All passed after the fix: A 3,000/3,000 in order; B 9/9; C 3/3 (each time the app saw a CANCEL right before the pause or close); D 49/49.

## Defect found and fixed (CLP-IMP-06)

Part C failed on the previous engine. In all three cases the app was left with both fingers down: after the pause it saw only `onVideoPause`, and after the disconnect and the close only `onClosed`. The head unit never sends the UP in those cases. An app that injects the touches therefore keeps a pressed button or a half-done pinch until the next touch. [CLP-IMP-06](CLP-IMP-06.md) delivers a raw CANCEL at the last position first.

## Limitations

Loopback stream transport only. The app is a model, not an Android view, and the SDK route that forwards the CANCEL is not run (it is an Android class). The CarLife protocol carries at most two fingers.
