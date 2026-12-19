# NovaCamera M0 handover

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
