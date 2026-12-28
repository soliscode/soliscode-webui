---
name: gates
description: Run the build and quality gates that apply to the current branch's changes and report green or the failures. Use before "commit and merge" (soliscode:proceed, step 7).
argument-hint: "[all | <gate>…]"
---

# Run the gates for this branch

The gate set is `tools/release/gates.list`, and `tools/release/gates.sh <gate>…` runs gates from it
one at a time, on a committed, clean tree. Serial matters: Maven and the client build both run
`buf generate`, whose `clean: true` deletes the other's output mid-build, so never run two gate
commands concurrently. `gates.sh` also records each pass for the tree, and a release reuses that
evidence.

1. **What changed**: `git diff --name-only main...HEAD` plus uncommitted files. With `all`, run every
   gate in `gates.list`; with gate names, run those.
2. **Select gates** (a path can select several rows):

   | Changed | Gates (names from `gates.list`) |
   |---|---|
   | `server/**`, `config/**`, any `pom.xml` | `server-verify` |
   | `protocol/**`, `metadata/**`, `buf.gen.yaml`, `buf.yaml` (shared by both languages) | `server-verify` and every `client-*` gate |
   | `client/**`, root `package.json`, `pnpm-lock.yaml`, `pnpm-workspace.yaml`, `turbo.json`, `eslint.config.mjs`, `knip.json`, `.dependency-cruiser.cjs`, `tsconfig*.json`, prettier config | `client-build client-typecheck client-lint client-test client-format client-arch client-knip security-lint-selftest security-sast security-csp` |
   | `tools/eslint-security/**` | `security-lint-selftest client-lint` |
   | `tools/semgrep/**` | `security-sast security-sast-test` |
   | `tools/csp/**` | `security-csp` |
   | `tools/client-version/**` | `client-version-test` |
   | `webui-datasource-spi` / `webui-datasource-tck` main sources, `tools/plugin-template/**` | `plugin-template` |
   | `client/packages/panel-sdk` main sources, `tools/pack-template/**` | `pack-template` |
   | the `ban-native-deps` rule, `tools/enforcer-selftest/**` | `enforcer-selftest` (after `server-verify`) |
   | `tools/release/**` | `release-selftest release-lock-selftest`; also `tools/release/registry.sh selftest` for `registry.sh` or `tools/release/verdaccio/**` (not in `gates.list`) |
   | `tools/e2e-monolith.sh`, `tools/monolith-jar*` | `monolith-jar-selftest` |
   | UI behaviour, server runtime, bundled metadata | `e2e-dev-harness`; `e2e-demo` / `e2e-demo-system` when those apps or their documents change |
   | `.claude/hooks/**`, `.codex/**` | `python3 -I .claude/hooks/protect-generated.py --selftest` (not in `gates.list`) |
   | `.github/workflows/**` | `client-format`; push the task branch, on the user's word, and read its run (`gh run list --branch <branch>`) |
   | markdown, `.claude/**`, `.agents/**`, `.codex/**` only | `client-format` |
   | anything no row matches | say so, and run `server-verify` plus the `client-*` gates rather than nothing |

3. **Run** them in the background with output to the scratchpad, and wait for the notification.
   `gates.sh` refuses a dirty working copy. A task's work is uncommitted until the user says "commit"
   (`CLAUDE.md`, "The soliscode plugin"), so run each selected gate's command (the second column of
   `gates.list`) directly, one at a time; nothing is recorded then. On a committed, clean branch, run
   `tools/release/gates.sh <selected…>`, which records each pass. Before an e2e gate, kill anything
   on 8080/4173/4174
   (`lsof -ti:8080,4173,4174 | xargs kill 2>/dev/null`).
4. **Report** each gate green or red with its first failing lines. Re-run a failure once
   (its command again, or `gates.sh <gate>` on a clean tree); if it then passes, report it as flaky
   with the failure, never as green.
