# Android motion smoothness after the desktop port

December 3, 2026. The owner reported an intermittent hesitation and could only partly reproduce it. We compared the tagged Android 0.1.9 source (`c7e1031`), the desktop-port test build and the corrected build using the same model inputs and simulated devices. The steady strokes matched. Changing a running pattern exposed excess points in both earlier builds, and the desktop port had also lengthened the manual Edge turnaround. The physical cause of the owner's observation remains unconfirmed.

## Points around an edit

On a single Original Handy, the app uses a sparse fit for ordinary strokes and a tighter fit for the stroke that joins two patterns. The sampler formerly applied the tight fit to the entire two-to-three-second window whenever it contained a join. A chat range edit made the final, still-ordinary Cloud half-stroke use six points in place of four. The correction selects the tolerance on each side of the join and includes the shared endpoint once. The joining stroke keeps its tighter position tolerance. [Sampler](../../core/src/main/kotlin/com/magichandy/mobile/core/motion/BufferedSampler.kt) · [Transition and long-stream regressions](../../core/src/test/kotlin/com/magichandy/mobile/core/motion/HandySamplingPolicyTest.kt)

These are the maximum counts in any rolling one-second interval of **scheduled motion**, across three edit times per scenario. Rapid edits alternate a 25% full sweep with a 32% shorter stroke. Both entry paths use the shipping encoders. These counts describe points the Handy receives to play in that second. An HTTP request or Bluetooth packet can carry several seconds of points.

| Original Handy replay | 0.1.9 release | Previous test APK | Corrected test APK |
|---|---:|---:|---:|
| Cloud, manual Edge and Return | 16 | 15 | 12 |
| Bluetooth, manual Edge and Return | 16 | 15 | 14 |
| Cloud, rapid chat edits | 26 | 21 | 19 |
| Bluetooth, rapid chat edits | 26 | 26 | 19 |

The corrected moving hold completes more strokes than the previous test build. In the 69.25-second manual Cloud replay that moved the whole-run total from 291 points to 300, while the busiest second fell from 15 to 12. The same release replay sent 321 points.

## Edge turnaround

From a 25% full sweep, a 10% moving hold over half the stroke reversed faster than the outgoing motion. The previous test build jumped from a half-width candidate straight to three-quarters travel. The corrected fitter also tries the width implied by the outgoing reversal rate and the Handy's calibrated travel speed. It verifies both reversal frequency and peak velocity on the compiled curve before accepting it. [Hold fitter](../../core/src/main/kotlin/com/magichandy/mobile/core/motion/HoldFit.kt)

| Measured after the hold settled | 0.1.9 release | Previous test APK | Corrected test APK |
|---|---:|---:|---:|
| Commanded stroke range | 25–75% | 12–87% | 23–77% |
| Median travel time between reversals | 841 ms | 1,261 ms | 908 ms |
| Median time within one percentage point of the tip, Bluetooth | 152 ms | 186 ms | 158 ms |
| Same measure on Cloud | 59 ms | 56 ms | 61 ms |

The tip interval includes the approach and departure. The position continued changing throughout it. The outgoing full sweep took 908 ms between reversals.

## Long playback

The first 12 seconds matched point for point between all three builds in all 210 steady cases. On the 715-second Original Handy command replay, manual and chat starts each produced 4,883 Bluetooth points and 3,308 Cloud points, including the same 787 reversal timestamps. All 18 edit replays per build retained strictly increasing point times, valid packet tails and zero movement writes following Stop.

A separate Handy 2 Pro case at 100% pace failed on both routes in the two earlier builds. When fitting the range from 115.857 s to 117.855 s, the sampler found a real reversal at 117.853 s. The last temporary sample rounded from 12% to 13% just two milliseconds later. This would have exceeded the model's 360 percentage-points-per-second limit. Playback stopped even though that temporary point lay beyond the next batch and had never been transmitted. The fitter now leaves that optional endpoint for the next pass. It continues to enforce the full limit on required endpoints and every transmitted segment. [Integer timing and refill boundary](../../core/src/main/kotlin/com/magichandy/mobile/core/motion/WireTiming.kt)

Every corrected case completed a ten-minute replay. Across 1,847,231 points there were zero stationary intervals from consecutive equal positions, zero missing authored knots and zero velocity-limit violations. The verification gate passed 1,180 tests, Android lint, screenshot verification and both minified APK content checks.

## Reproduction and local evidence

Run the existing atlas procedure with `MAGICHANDY_ATLAS_HORIZON_MS=600000` for the ten-minute sampler comparison. The public playback tests use `MAGICHANDY_WIRE_STEADY_MS=715000` for the longer end-to-end wire capture. The local evidence archive includes the scripted edit replay, decoded points, timing measurements and figure source. [Capture procedure](../../tools/motion-review/README.md) · [Command plots](../../build/motion-review/smoothness/command-comparison.png) · [Evidence archive](../../build/motion-review/smoothness/command-evidence.zip)
