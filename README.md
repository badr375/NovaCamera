# NovaCamera

NovaCamera is an original native Android computational photography project, initially optimized and validated on the Samsung Galaxy S24. It aims for fast, polished camera interactions, natural and premium image rendering, and intelligent composition assistance. Its interface will be visually distinct and its processing independently developed.

## Current milestone: M0 — Device capability diagnostics

Before promising any camera mode or image quality, discover what the actual reference phone exposes to a third-party app. Build a diagnostic APK, collect a sanitized capability report from the phone, and validate basic capture.

- [Shared AI engineering rules](AGENTS.md)
- [Claude Code instructions](CLAUDE.md)
- [Product and engineering specification](docs/PROJECT_SPEC.md)
- [Roadmap](docs/ROADMAP.md)
- [Current project state and handover](docs/HANDOVER.md)

## Development workflow

Use GitHub issues for scope, isolated branches and pull requests for changes, automated tests/CI for evidence, and the handover log to persist progress independently of any AI session. The owner tests APK builds on the physical phone and approves merges.

## Status

Planning/bootstrap only. No camera engine, APK, models, or image-quality results have yet been implemented or verified.
