---
name: gates
description: Run the build and quality gates that apply to the current branch's changes (server, client, template gates, release selftest, e2e) and report green or the failures. Use before opening or merging an MR.
argument-hint: "[all]"
---

# Run the gates for this branch

1. **What changed**: `git diff --name-only main...HEAD` plus uncommitted changes. With `all`, run
   everything below.
2. **Pick the gates**:

   | Changed | Run |
   |---|---|
   | `server/**`, any `pom.xml` | `mvn verify` (whole reactor; a single module can miss downstream breakage) |
   | `client/**`, `metadata/**`, `protocol/**` | `pnpm format:check`, `typecheck`, `lint`, `build`, `test`, `arch`, `knip`, `lint:selftest`, `sast`, `csp:test` |
   | `webui-datasource-spi` or `webui-datasource-tck` main sources | `tools/plugin-template/verify.sh` |
   | `client/packages/panel-sdk` main sources | `tools/pack-template/verify.sh` |
   | the `ban-native-deps` enforcer rule | `tools/enforcer-selftest/selftest.sh` (after `mvn verify`) |
   | `tools/release/**` | `python3 tools/release/release_lib.py selftest` |
   | UI behaviour, server runtime, metadata documents | dev-harness e2e |
   | docs only | none; say so |

3. **Run them** in the background, logging to the scratchpad, and filter the logs
   (`grep -E "Tests run|BUILD|ERROR|error|✗"`). Client gates and `mvn verify` can run in parallel.
   E2E must not overlap `mvn`: run it last, after
   `lsof -ti:8080,4173,4174 | xargs kill 2>/dev/null`.
4. **Report** each gate as green or red with the first failing lines. A flaky failure is re-run once
   and reported as flaky, never silently retried until green.
