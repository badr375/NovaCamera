# 0.5.5 · Guide continuity and paired lab trial

#10 / #11, astra/director-live-framing. A 0.5.4 guide could vanish after one absent observation, a changed action, a move or a timeout. A correction can also be complete. A confirmed guide now tolerates weak/missing evidence without refreshing its 1300 ms deadline. Multiple regions hide advice immediately. Only the same nearby action can resume after one ambiguous grid within that deadline. A second ambiguous grid, invalid projection or reset clears the lock. A small dead band prevents centring chatter. Camera Lab records the last exit reason. This describes observations, not physical identity. No capture or HDR changes.

Debug only, opt in via Camera Lab > Essai A/B in Photo at 1× with Director enabled. Follow the prompts separately for one object, one face, and two competing objects on a busy background. Keep still until completion. The paired trial uses the same 12 grid observations and available face evidence. It compares the reference decision rule with a diagonal Gaussian luminance/position model fitted to one reliable region, allowed to predict one observation. It cannot discover semantic identities. Both replay the same three-observation lock without the live grace period. Scores are expected region/type or correct abstention, visible samples, visible-to-hidden transitions and incremental model time. These are proxies, not actual UI frames or ground truth. No pixels saved, no new dependencies, no model output to the live camera.

Synthetic sequences only, including simulated HAL face data. See PR for exact results. Device accuracy, preview and shutter responsiveness and power remain unverified. Do not promote the model without repeated hardware comparisons and separate sustained power and frame timing measurements. Remove the debug experiment after evaluation.

# 0.5.4 · Director fallback when ImageAnalysis is unbound

Issue #10, PR #11. Keep the existing camera session and HDR pipeline. In Photo and Social, if CameraX dropped analysis, Director can sample the displayed preview while streaming, focused and idle. Reduce to 48×64 in memory, then run the existing framing logic off the UI thread without updating scene or capture settings. Display coordinates already include crop and mirroring. No preview images are stored or sent.

Camera Lab shows the pre-settings result count and read time or a blocking reason. Sampling pauses under dialogs. The initial bitmap read is synchronous and can affect responsiveness. Device performance and OEM binding constraints remain unverified. Check rear Photo 1× 4:5 HDR Auto with one isolated coloured box for three seconds, then inspect Director before settings. See PR for build and test evidence.

# 0.5.3 · Director diagnostics at Settings entry

Issue #10 and PR #11 on `astra/director-live-framing`. Check the PR for test evidence. No merge.

Settings and Camera Lab are dialogs in CameraActivity. Neither directly unbinds the use cases nor resets the guide. The previous display mixed a missing session with unbound analysis. The 950 ms age check could also label a reset as an expired decision. In Photo, the existing bind retry can remove ImageAnalysis while leaving preview and capture available. The trigger for any particular device remains unknown.

The first Settings tap now freezes a text reading in the menu callback. Lab displays it above a second reading with elapsed time. Comparison covers session availability, analysis binding, observations since the most recent camera status, guide gate and draw state. No files, frames, location or persistent history. Only the separate Diagnostics button launches another activity. Capture and HDR paths unchanged.

One physical check: aim rear Photo at 1× at one contrasting object for two seconds, open Settings, wait two seconds and enter Camera Lab. Compare the two Director readings. Keep device output private.

---

# 0.5.2 · Director diagnostics and one-action guidance

Issue #10, PR #11, branch `astra/director-live-framing`, continuing 182c802. See the PR for the exact build and tests. Do not merge without owner approval.

0.5.1 required a face width of 9–32%, height of 9–34%, a central target, 1.6× zoom headroom and no competing priority hint. The face brackets did not use those gates. A preview-only bind can also lack the analysis stream. The old 650 ms expiry started after lock, but a sample gap over 600 ms reset the pending lock. The exact field failure is unknown.

Camera Lab now reports grid availability, projection, target selection, stability, rendering and expiry in a transient Director line. No image, facial coordinates or history are written. A single eligible face takes precedence. Without one, visible luma and chroma components compete by area. Multiple faces or comparably strong regions suppress the suggestion. Check local subject brightness against bright surroundings before recommending motion, reframing or a supported manual zoom. The new overlay owns guidance in Photo and Social. Original HDR inputs, processing and camera commands remain separate.

## Offline comparison

On the development host, compare the 0.5.1 composition gate against the revised policy at 1×. Use 16×12 YCbCr box samples. The two portrait cases use the same simulated HAL rectangle (centre .52/.40, size .54/.50). These are fixture outcomes, not hardware tests. Legacy text hints outside the composition frame are excluded.

| Fixture | Previous guide | Revised | Revised with experimental mask |
| --- | --- | --- | --- |
| Close face | None | Step back | Step back |
| Isolated flower | None | Zoom to 1.4× | Zoom to 1.4× |
| Dark face against bright backdrop | None | Move toward light | Move toward light |

The offline candidate was a random forest of eight depth-five trees trained on 350 synthetic grids (seed 17) with colour and luminance differences from the median and centre distance. Its foreground probability threshold was 0.7. It replaced the non-face segmentation only. The same HAL face and light logic takes priority in both versions. It added no useful change here. No model, weights or new dependency shipped. No conclusion about device throughput.

Fixtures used locally only: public-domain US Navy Grace Hopper portrait from Matplotlib (crop 54,55–450,515), with a synthetic darkened oval and bright background for the third scene. Object from scikit-learn [flower.jpg](https://www.flickr.com/photos/vultilion/6056698931/sizes/z/in/photostream/) by danielbuechele, [CC BY 2.0](https://creativecommons.org/licenses/by/2.0/), centred on a 960×720 dark border. No private images.

One phone check: Photo, rear 1×, Director on. Hold on a single strongly coloured object filling roughly a quarter of the viewfinder width against a plain light wall for two seconds. Keep aiming, open Camera Lab and read the Director line. Remaining uncertainties include stream availability with Ultra HDR, real preview smoothness, latency and subject selection on cluttered backgrounds.

---

# NovaCamera 0.5.1 · Director framing

2026-12-20 · [#10](https://github.com/badr375/NovaCamera/issues/10) · [PR #11](https://github.com/badr375/NovaCamera/pull/11) · `astra/director-live-framing` from main `2af7002`. No merge. Follow the PR head for CI status and the signed debug artifact.

Photo and Social reuse HAL faces and the existing analysis grid. The display layer uses CameraX sensor-to-view mapping for faces and the shared ViewPort crop, image rotation and front reflection for the grid. Only a single face of moderate size or an isolated contrast region qualifies. A region can be a background object. This is a geometric heuristic with no model or new stream. When the device drops the analysis stream, only face guidance is possible.

Three consistent samples establish a lock. A miss cancels it and missing updates expire after 650 ms. The outline previews a tighter composition. Manually aim at its centre and zoom to the indicated ratio. A zoom alone crops around the current centre. HDR Auto appears only when the session and scene support it. No camera command or change to HDR processing comes from this overlay.

Local Kotlin/JUnit checks passed for projection, crop bounds, jitter, loss, competing regions and zoom limits. CI also exercises the Android matrix test. Before approval on the S24:

1. Try one face, then two faces and a blank wall. Check that a lost target clears. Try one contrasting object on a plain surface.
2. Check front and rear alignment in all ratios. Change zoom manually, switch modes and disable Director. Check focus gestures and the lack of automatic camera changes.
3. Compare matched backlit Photo shots with 0.5. Inspect HDR in Gallery and confirm that saved photos contain no guide. Keep all device data private.

---

# NovaCamera handover

Updated 2026-12-19 by Astra on `astra/issue-1-device-probe`. See [issue #1](https://github.com/badr375/NovaCamera/issues/1), [PR #2](https://github.com/badr375/NovaCamera/pull/2) and the [test guide](M0.md).

## Review candidate 0.1.1

- Branch `astra/issue-1-device-probe` on PR #2. First review checkpoint `500fa22` passed [GitHub Actions](https://github.com/badr375/NovaCamera/actions/runs/50507360060). Check the PR for the current head and artifact.
- This revision passed local testDebugUnitTest (12 JVM and four Robolectric tests), lintDebug (zero errors, 11 warnings), and assembleDebug. Gradle resolves and verifies the API 35 test runtime before the tests. The Actions workflow also handles PRs stacked on this branch.
- Addressed both reviews with individual metadata reads, status distinctions, additional image pipeline keys, an explicit lens picker, zoom observations, correlated still evidence, timing context, orientation handling and recoverable error paths. Version 2 of the report keeps unverified evidence null. See [field test](M0.md).
- Open risks include vendor callbacks, rotation, capture interruption and file orientation. Recheck the modified flows on hardware. The debug key changes with each fresh runner. Compile SDK 37 and native extension capture are separate evaluations.
- No device data or private photos on GitHub. No merge or release without owner approval.

## Review decisions

The independent [issue review](https://github.com/badr375/NovaCamera/issues/1#issuecomment-7869507951) informed the Camera2 inventory, CameraX implementation, session queries, extension formats, separate physical membership, near-press preview metadata, timings and explicit evidence states. We only enumerate IDs supplied by the public API. Unlisted ID guessing would not prove usable camera access. The scanner checks public calibration key presence. Raw matrix values and dynamic noise measurements are deferred until capture tests justify them.

JPEG is the baseline. Keep CameraX for routine use if device evidence supports it. Consider a dedicated Camera2 capture path only for measured needs such as RAW bursts or frame-level physical routing. Compare native extensions and Ultra HDR first. Use repeatable, consented fixtures for rendering profiles and evaluate composition guidance with lens and movement options before costly crops.

## Next action

Claude should check #2 for the exact commit, independently review frame matching and the lifecycle regression checks. The owner can validate these changes in the M1 build stacked on this branch. Keep #1 open until the regression evidence and approval are in. Coordinate through #3 for M1. Do not merge M1 into this branch. Retarget it after M0 lands.
