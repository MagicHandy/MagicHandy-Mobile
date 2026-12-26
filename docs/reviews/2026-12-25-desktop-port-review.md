# Desktop changes to bring to Android through MagicHandy v1.4.0

Reviewed December 25, 2026. [Mobile v0.1.10](https://github.com/MagicHandy/MagicHandy-Mobile/tree/v0.1.10) (`6c99895`) last incorporated selected desktop changes through [alpha.94](../../PARITY.md) (`d8b484be`). The [desktop comparison](https://github.com/MagicHandy/MagicHandy/compare/v0.1.0-alpha.94...v1.4.0) covers 26 non-merge commits across seven releases, ending at v1.4.0 (`30ec7bcf`, December 19). Both main branches were verified on GitHub. The local desktop checkout contains work based on v1.0.0 and was left untouched.

**Ship the control and playback fixes first.** A valid request to silence just the vibrator can currently be lost. A linked Cloud run also has less time to refill, and some fast runs stop over a point the device would never receive. These issues reproduced in Android JVM simulations. The experiments below used isolated test sources and simulated peers. No shipping implementation or reference fixture changed.

## 1. First release

| Priority | Work | Scope | Release test |
|---|---|---|---|
| 1 | Honor vibration-only requests and reject unavailable solo starts | Chat, session admission, engine | Zero silences only that output. No planner calls when a sole device cannot play. |
| 2 | Finish the buffered timing fix from [v1.2.0](https://github.com/MagicHandy/MagicHandy/blob/v1.4.0/docs/motion-smoothness-review-2026-12-13.md) | Sampler | Every transmitted segment still passes speed and position checks. Recheck rapid edits, Edge and long runs. |
| 3 | Give linked Cloud playback adequate refill time and explain why a run ended | Scheduler, Intiface, fault display | A 2.4 s delayed refill succeeds in the reference case. Exhaustion and link loss stop the whole run. |
| 4 | Bound runaway plans and improve local repair | Planner and provider clients | Keep current output on rejection. Stop cancels the attempt and invalidates every late reply. |

### 1.1 Vibration controls and readiness

The [packaged schemas](../../core/src/main/resources/chat/contracts.json) use `vibration_level`. [VibratorProposal.kt][proposal] reads `vibration_level_percent`. With an active English Layered score and a linked vibrator, [validateProposal][validation] accepted the following response for both Simple and Intermediate capabilities.

```json
{"action":"none","edits":[],"reply":"Received.","vibration_level":0}
```

Levels 0, 25 and null all produced **no vibration change**. This affects ordinary Chat. Emergency Stop has its own direct route. This mismatch predates the new features and should be fixed before expanding the schema.

- Decode the field the contract actually supplies. Preserve the distinction between null (unchanged), 0 (silence) and a positive percentage of the saved Max. Renaming the key alone is insufficient. [Follow with two zero endpoints][envelope] inherits movement, so it would still play. In the probe a follow input of 0.8 produced 0.8 at 0–0, 0.2 at 0–25 and 0.6 at 0–75. Preserve Advanced Follow semantics and map a compact zero to explicit Off. Check the final scalar commands under a lowered Max and verify that the linked stroke is unchanged.
- [Android already supports solo envelopes][playback]. With only a simulated vibrator connected and Max reduced to zero, starting Autopilot still produced two calls to the fake planner and showed Active and Playing within one virtual second. This measures admission and UI state only. The transport still caps output. [Roster selection][playback] checks membership and connection, while [the prompt][proposal] silently omits a zero-Max device.
- Adopt the [v1.1 readiness checks][readiness] before planning and again at admission. Distinguish an unselected or lost device, an active test, zero Max and a ceiling too low for one motor step. Explain the specific remedy. Require a playable initial choice. Recheck the same run and participants before accepting a combined change. A stale plan, test or reconnect must never restore motion after Stop.

### 1.2 An unsent point can end a fast run

[WireTiming.makeRoom][wire] handles an artificial final point when its velocity is impossible. Its later interpolation check can still reject the same disposable leg. [Desktop’s fix][desktop-wire] defers a final leg only when it starts at a mandatory point at or beyond the required tail and ends at a nonmandatory probe.

A five-minute simulation used [ScoreTimeline.bufferedSampler][timeline] with a single Handy 2 Standard on Cloud, default Layered values, speed 100 and seeds 1–48 plus 731. The 16-cycle control completed all 49 runs. With the default 64 cycles, **four of 49** failed with `Retimed stroke exceeds interpolation tolerance`.

| Seed | Start of failing sampling window | Replaying that seed with the desktop rule |
|---|---:|---|
| 4 | 15.770 s | Completed 300 s |
| 17 | 16.717 s | Completed 300 s |
| 27 | 188.360 s | Completed 300 s |
| 1 | 282.922 s | Completed 300 s |

The trial added the guard before fitting the final leg in a copy of the Kotlin sampler. The seeds provide deterministic regression cases. The sample cannot predict failure frequency in use. Changing only the Layered defaults to the new desktop values also exposed a failure at 52.352 s with 16 cycles and seed 731. The same guard cleared it.

Add these cases to [HandySamplingPolicyTest][sampling-tests] first. Require monotonic timestamps, preserved mandatory turns, immutable submitted points and full velocity and interpolation checks for everything transmitted. Replay the [210-case atlas](../../tools/motion-review/README.md) before updating any goldens. The Original Bluetooth comparison with Android’s seed 17 ran for five minutes without reproducing the desktop’s 204-second stop.

### 1.3 Linked Cloud playback and fault reporting

[ManualPlayback][manual] enables the longer Cloud refill margin only for a single owner. Adding a timed vibrator selects the shorter 1.5–2.0 s policy. [TimedPlayback][timed] ends the run when its shared frames expire while the next Cloud write is pending.

The experiment delayed the eighth active refill in [the Android Cloud replay][capture]. The linked case added one inert timed vibrator with a 100 ms interval. The trial applied the existing solo Cloud lead when the only buffered device was a Cloud Handy and the other participant was a vibrator. Recovery stayed disabled. Positive margins show time left on the previous accepted batch at arrival.

| Extra delay | Solo, current | Linked, current | Linked, trial |
|---|---:|---:|---:|
| 1.0 s | +1,500 ms | +500 ms | +1,500 ms |
| 1.8 s | +700 ms | Stopped | +700 ms |
| 2.4 s | +100 ms | Stopped | +100 ms |
| 3.2 s | Stopped | Stopped | Stopped |

All stopped cases reported starvation. The trial issued one Play per run and no further Add or timed output during the six seconds observed after explicit Stop. Measure the added delay before an edit or Edge takes effect and exercise Stop during a blocked refill before shipping. Preserve the finite motor-test deadline. Android has a shared buffer, so the [desktop’s independent envelope size and grace period](https://github.com/MagicHandy/MagicHandy/blob/v1.4.0/docs/releases/v1.3.1.md) are poor defaults here.

[ButtplugSocket][socket] currently sends both device removal and addition to the same index-change callback. [IntifaceHub][hub] invalidates the lease, but the reason disappears by the time [Devices][devices] stops the run. Carry a typed cause for confirmed removal of the selected binding, bridge session failure and buffer exhaustion. Give Chat and Live a route to Devices, retain redacted evidence and preserve the Stop receipt separately. An index change alone cannot prove a disconnect. Test same-index replacement, late writes and lost sockets during edits.

Keep [Android’s whole-run Stop policy](../mobile-system-design.md#31-states-shared-by-every-device) and unconfirmed bridge-only receipts. Skip desktop’s optional [continue on healthy devices](https://github.com/MagicHandy/MagicHandy/blob/v1.4.0/docs/linked-vibrator-removal.md). Keep production Cloud recovery disabled pending the [firmware evidence](2026-12-03-desktop-port-plan.md) already required.

### 1.4 Autopilot reliability

- Apply the [ChatGPT stream limits][hosted] only to structured continuous motion planning. [ResponsesProvider][responses] currently allows 1 MiB of decoded output and already handles nested usage errors. Reject a plan over 8,192 decoded UTF-8 bytes or more than 256 consecutive whitespace bytes across deltas. Bound stalls and log counts and timing only. Keep ordinary Chat and spoken check-ins unchanged. Exercise the boundary, split whitespace, incomplete events and cancellation.
- [Planner.decide][planner] turns several validation failures into a missed decision. Port [one local correction][compact] for eligible active Simple and Intermediate plans with invalid geometry, conflicting axes or unusable rebounds. Use the same schema, limits and admitted history. Reject conflicting edits. Update [ScoreEdits][edits] and its schema to accept disjoint fields split across control groups and equivalent absolute and relative endpoint choices exactly once. Test a one-end adjustment and the actual full-length strokes in a requested mix.
- Preserve [mobile’s existing retry and account holds][pilot]. Show the reason and next retry after repeated invalid decisions. Check the selected planner can prepare a return before offering automatic Edge. Failed autonomous actions must retain backoff and manual Return. Keep the opt-in off by default and keep spoken or typed “pause” as emergency Stop.

## 2. Next feature release

### 2.1 Make requested pace more predictable

Start with [desktop’s two Layered defaults][stroke] for **new** scores. Reduce pace variation from 12% to 4% and pace-layer depth from 20% to 8%. Keep authored values and old serialized scores intact. Android’s [LayeredScore][layered] currently has the older defaults.

The Android probe held geometry and seeds 1–12 constant on an Original Handy. It sampled one compiled loop at 1 ms intervals and converted mean travel back to the app’s speed scale. Each cell is the mean across 12 seeds. These are estimates of commanded travel. They exclude retarget delays and physical carriage behavior.

| Requested setting | Current defaults | Trial defaults |
|---:|---:|---:|
| 25 | 21.3 | 23.6 |
| 50 | 43.5 | 47.5 |
| 75 | 63.9 | 66.8 |

Then adopt [v1.4.0’s pace history and timing][pace] in two steps.

1. Let Advanced Layered planning see up to six matched settings and fitted pace estimates, marking changes from Chat. Use the last applied fit on a hold, including after speed or seed changes. Omit stale or unavailable estimates, native tempo, vibrator-only turns and unrelated technical planning. [PlanFacts][planner] currently supplies speed settings alone. Keep the separate English hosted `directional_speed` operation narrow. A general “faster” may ease an unrestricted slow return. An exact speed adjustment changes only that setting. Preserve explicit directional choices, range, counts, pattern and user limits.
2. Make the eight frequency levels a preference for Advanced motion decisions. Change the prompt, schema and [scheduler][timing] together to permit 4–300 seconds, with the existing window as guidance and fallback. Preserve Simple, Intermediate and check-in timing. Budget for as many as 15 scheduled decisions a minute at the shortest interval. Show the usage trade-off in the current Autopilot sheet. A four-second choice that takes nine seconds to generate gets its full interval from application. Never catch up by sending multiple edits.

### 2.2 Add vibration phrases after the basic controls work

Port [ADR 0078][phrases] with the [v1.2 mode-specific schema][hosted] from the outset. Give Advanced models one to six beats, optional rests, rise timing, accents, build and fade. Keep the four-field format valid. Preserve phase for identical patterns, match the outgoing level on edits and honor explicit restart. A rest uses the requested minimum. Off and Stop must silence immediately.

[MotionEngine][engine] currently resets the vibration clock on every accepted assignment. Keep waveform selection and transitions on the engine side, with transport quantization and final Max enforcement. Provide bounded feedback about repeated positive motor levels so the planner can distinguish a flat output from an intentional rest. Never raise Max or widen the requested range to create variation. Regenerate only affected contract fixtures and verify all five locales and capability levels, including local and hosted responses.

## 3. Retain, test or defer

| Desktop work | Android decision |
|---|---|
| v1.0 fault restoration, position display and Edge | Chat and Live already show current faults. Settings retains the last fault. Optionally restore a dated banner only if it was still active at exit. Never infer that from the archive alone or obscure unresolved Stop evidence. Position already waits for commanded data. |
| v1.1–1.2 turns, joins and Edge | [Android already splits sampling tolerances and fits hold width](2026-12-03-motion-smoothness.md). [TurnBridge][turn] already makes monotone joins. Compare smoother reversals, short directional gestures and edits during a pending join before changing the fitter. Test queued and partially submitted joins separately and require an acknowledged hold before showing it as reached. Preserve the single Original Bluetooth policy. |
| v1.2–1.3.1 speech | [Android voice](../voice-design.md) already uses Parakeet, Silero, gain control, short Stop checks and resumable downloads. Add noisy and quiet post-silence Stop tests, interrupted-download and failed-send tests. Evaluate Japanese and Chinese recognition separately for Android memory use, heat, latency and accuracy. Defer the Windows speech.cpp runner, Vulkan packaging and browser microphone settings. |
| Other desktop changes | Skip managed GPU tuning, installer fixes, Go-specific updates, local controller HTTP changes, idle web streaming and desktop-only modes. Keep the native Android service, journal, direct Stop path and single output engine. |

## 4. Verification and limits

A fresh run of the unmodified JVM suites passed 333 core and 300 transport tests. Spotless checks passed. JUnit excluded two methods in [IntifaceLinearTest][bridge-tests] because they infer non-Unit return types. The oversized catalog and killed-bridge recovery tests both passed when run separately with explicit `Unit` in a temporary copy. Correct those signatures and confirm discovery before relying on the suite for linked-device changes.

The additional experiments used an isolated Gradle test source set, virtual time, a fake planner, in-memory Cloud responses and a timed vibrator substitute. They demonstrate Android scheduling and contract behavior. Physical tracking, Bluetooth stability, phone performance and live provider quality remain unverified. The [parity baseline](../../PARITY.md) still describes the shipping app.

[proposal]: ../../core/src/main/kotlin/com/magichandy/mobile/core/chat/VibratorProposal.kt
[validation]: ../../core/src/main/kotlin/com/magichandy/mobile/core/chat/StructuredTurn.kt
[envelope]: ../../core/src/main/kotlin/com/magichandy/mobile/core/score/VibrationEnvelope.kt
[playback]: ../../core/src/main/kotlin/com/magichandy/mobile/core/session/DevicePlayback.kt
[wire]: ../../core/src/main/kotlin/com/magichandy/mobile/core/motion/WireTiming.kt
[timeline]: ../../core/src/main/kotlin/com/magichandy/mobile/core/motion/ScoreTimeline.kt
[manual]: ../../core/src/main/kotlin/com/magichandy/mobile/core/motion/ManualPlayback.kt
[timed]: ../../core/src/main/kotlin/com/magichandy/mobile/core/motion/TimedPlayback.kt
[devices]: ../../core/src/main/kotlin/com/magichandy/mobile/core/session/Devices.kt
[planner]: ../../core/src/main/kotlin/com/magichandy/mobile/core/autopilot/Planner.kt
[edits]: ../../core/src/main/kotlin/com/magichandy/mobile/core/chat/ScoreEdits.kt
[pilot]: ../../core/src/main/kotlin/com/magichandy/mobile/core/session/Autopilot.kt
[timing]: ../../core/src/main/kotlin/com/magichandy/mobile/core/autopilot/Timing.kt
[engine]: ../../core/src/main/kotlin/com/magichandy/mobile/core/motion/MotionEngine.kt
[layered]: ../../core/src/main/kotlin/com/magichandy/mobile/core/score/LayeredScore.kt
[turn]: ../../core/src/main/kotlin/com/magichandy/mobile/core/motion/TurnBridge.kt
[sampling-tests]: ../../core/src/test/kotlin/com/magichandy/mobile/core/motion/HandySamplingPolicyTest.kt
[capture]: ../../transport/src/test/kotlin/com/magichandy/mobile/transport/handy/HandyMotionCaptureTest.kt
[bridge-tests]: ../../transport/src/test/kotlin/com/magichandy/mobile/transport/intiface/IntifaceLinearTest.kt
[socket]: ../../transport/src/main/kotlin/com/magichandy/mobile/transport/intiface/ButtplugSocket.kt
[hub]: ../../transport/src/main/kotlin/com/magichandy/mobile/transport/intiface/IntifaceHub.kt
[responses]: ../../transport/src/main/kotlin/com/magichandy/mobile/transport/providers/ResponsesProvider.kt
[readiness]: https://github.com/MagicHandy/MagicHandy/blob/v1.4.0/docs/vibrator-autopilot-review-2026-12-11.md
[desktop-wire]: https://github.com/MagicHandy/MagicHandy/blob/v1.4.0/internal/motion/sampling_timing.go
[hosted]: https://github.com/MagicHandy/MagicHandy/blob/v1.4.0/docs/autopilot-follow-up-2026-12-13.md
[compact]: https://github.com/MagicHandy/MagicHandy/blob/v1.4.0/docs/autopilot-compact-review.md
[stroke]: https://github.com/MagicHandy/MagicHandy/blob/v1.4.0/docs/stroker-flow-review-2026-12-12.md
[pace]: https://github.com/MagicHandy/MagicHandy/blob/v1.4.0/docs/autopilot-timing-pace-2026-12-19.md
[phrases]: https://github.com/MagicHandy/MagicHandy/blob/v1.4.0/docs/decisions/0078-vibration-phrases.md
