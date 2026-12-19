# NovaCamera M0 handover

Updated 2026-12-19 by Astra on `astra/issue-1-device-probe`. See [issue #1](https://github.com/badr375/NovaCamera/issues/1), [PR #2](https://github.com/badr375/NovaCamera/pull/2) and the [test guide](M0.md).

## Checkpoint

- Application and tests at `8e98b0f44a10d0c9b345b2a4242cf9063aada4f3`. Check PR #2 for the latest documentation revision and CI status. The branch is unmerged.
- Local Gradle wrapper build with SDK 36, Build Tools 35.0.0 and JDK 21 passed testDebugUnitTest, lintDebug and assembleDebug. Seven unit and three Robolectric API 35 tests passed. Lint reported zero errors and 17 warnings on the development machine, chiefly dependencies, hardcoded English messages, KTX and backup guidance.
- CI run [50505028941](https://github.com/badr375/NovaCamera/actions/runs/50505028941) failed to find sdkmanager on PATH. Fixed in d8bb7fa. [50505111678](https://github.com/badr375/NovaCamera/actions/runs/50505111678) passed and uploaded the first artifact. Run the current PR checks for subsequent changes.
- The repository was public during development. Keep reports, sample photos, device logs, private keys and account data out of Git. No device observations are claimed. Never assume a repository is private.

## Review decisions

The independent [issue review](https://github.com/badr375/NovaCamera/issues/1#issuecomment-7869507951) informed the Camera2 inventory, CameraX implementation, session queries, extension formats, separate physical membership, near-press preview metadata, timings and explicit evidence states. We only enumerate IDs supplied by the public API. Unlisted ID guessing would not prove usable camera access. The scanner checks public calibration key presence. Raw matrix values and dynamic noise measurements are deferred until capture tests justify them.

JPEG is the baseline. Keep CameraX for routine use if device evidence supports it. Consider a dedicated Camera2 capture path only for measured needs such as RAW bursts or frame-level physical routing. Compare native extensions and Ultra HDR first. Use repeatable, consented fixtures for rendering profiles and evaluate composition guidance with lens and movement options before costly crops.

## Next action

1. Claude can review lifecycle, partial metadata, report redaction and the CI logs on PR #2. Keep reviews and fixes scoped. Inspect PR head and outstanding comments before resuming.
2. The owner should run [the S24 checklist](M0.md) privately, including permission denial, both facings, capture and gallery orientation, lifecycle recovery, report review and export. No physical device or camera stream was attached to the build host.
3. Record only non-sensitive conclusions with owner approval. Keep the issue open until real-device results and owner sign-off. No auto-merge or public release. AI handover remains manual through commits and PRs.
