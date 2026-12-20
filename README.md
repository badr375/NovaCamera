# NovaCamera

NovaCamera is an original native Android computational photography project, initially optimized and validated on the Samsung Galaxy S24. It aims for fast, polished camera interactions, natural and premium image rendering, and intelligent composition assistance. Its interface will be visually distinct and its processing independently developed.

## Current release: 0.5 — [what's new](docs/RELEASE-0.5.md)

## Previous milestone: M1 — Core camera ([details](docs/M1.md))

M0 diagnostics are merged and remain available inside the app (Camera lab → Diagnostics).

## M0 — Device capability diagnostics

[Install and test the diagnostic APK](docs/M0.md) · [GitHub Actions builds](https://github.com/badr375/NovaCamera/actions)

The M0 app offers a live preview, JPEG capture, front/back switching and supported zoom presets. Open Report for the Camera2 inventory, observed CameraX events and user-controlled JSON export. Never post device reports, images or identifiers on a public issue.

- [Shared AI engineering rules](AGENTS.md)
- [Claude Code instructions](CLAUDE.md)
- [Product and engineering specification](docs/PROJECT_SPEC.md)
- [Roadmap](docs/ROADMAP.md)
- [Current project state and handover](docs/HANDOVER.md)

## Development workflow

Use GitHub issues for scope, isolated branches and pull requests for changes, automated tests/CI for evidence, and the handover log to persist progress independently of any AI session. The owner tests APK builds on the physical phone and approves merges.

## Status

The debug build is implemented on the issue #1 branch. The review fixes still need a physical check for lens evidence, gallery orientation and interruption handling. AI features and custom image rendering remain future work.
