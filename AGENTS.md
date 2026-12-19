# Shared engineering instructions — NovaCamera

Applies to all human and AI contributors, including ChatGPT/Codex and Claude Code.

## Start every task
1. Read README.md, docs/PROJECT_SPEC.md, docs/ROADMAP.md, and docs/HANDOVER.md. Check open GitHub issues, PRs, the latest main branch and recent commits.
2. Claim a scoped issue by noting the intended work and branch on the issue. If another contributor is actively changing the same code, coordinate before editing.
3. Start from the latest main in a distinct branch such as astra/issue-1-device-probe or claude/issue-1-review. Never write experimental changes straight to main. Do not force-push, delete branches, or merge without owner approval.
4. Before coding, state assumptions, proposed approach, acceptance criteria and any API/device uncertainty. Verify official Android documentation, current SDK/build tooling, and relevant source licenses.

## Engineering rules
- Target the owner's Galaxy S24 first; do not assume its model variant, SoC, sensor, or firmware. Device capability discovery drives runtime decisions.
- Prefer Kotlin, standard Android APIs, and a modular architecture. Use native Camera2 where detailed hardware control is required and evaluate CameraX where its abstractions are appropriate. Avoid unnecessary dependencies.
- No exact copies of Apple's UI, branded assets, or proprietary algorithms. Develop a distinct premium visual identity and independent, measurable image processing.
- Do not claim an unavailable sensor, lens, OEM processing mode, or Apple-equivalent quality. Report native support, custom fallback, unsupported, and unverified states separately.
- Make capability checks, failure handling, permissions, lifecycle, thermal/memory limits, responsiveness, and privacy part of the architecture.
- Prefer on-device processing. Do not upload photos, location, diagnostic identifiers, or other private data without explicit informed owner consent. No secrets in source control.
- Use licensed/owner-supplied imagery and datasets; document provenance, consent, and licenses. Use controlled, paired image-quality evaluations, and distinguish simulation from real-device evidence.
- No API charges, new paid services, release/publication, or external data sharing without owner approval.

## Testing and handover
- Work in small, testable increments. Compile and run real applicable tests; report actual results, not claims. Test camera behavior on the physical S24 when needed; emulators cannot prove sensor support.
- CI should build a debug APK and upload an artifact. Do not fabricate a successful build or installation.
- For every PR: include issue, implementation summary, tests/logs, device limitations, remaining work, and safe test instructions.
- Ask the other AI for a focused review of a completed PR or unresolved blocker. A review identifies concrete defects, recommends changes and checks evidence; do not redo entire implementations without reason.
- Commit checkpoints early and often. Before stopping, update docs/HANDOVER.md in the working branch and leave a comment on the issue or PR with the branch, latest commit, completed work, exact test state, blocker, and next action. Keep main's handover state updated through reviewed PRs. This enables manual continuation after plan limits or session changes.
- The next agent reads the handover and inspects the relevant branch/PR, rather than starting over. If no checkpoint exists, reconstruct only from available git history; unsaved work may be lost.
