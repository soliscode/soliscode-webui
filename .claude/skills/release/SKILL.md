---
name: release
description: Cut a framework release (0.1.N, all Maven modules and npm packages in lockstep) with tools/release, from gates to publish.
argument-hint: "[--push]"
disable-model-invocation: true
---

# Cut a release

Follow `tools/release/README.md`; it is the source of truth and this is the order. Publishing cannot
be undone, so confirm the version and the caller-visible notes with the user before `release.sh`.

1. On a clean, up-to-date `main` (`git status`, `git pull --ff-only`).
2. `tools/release/registry.sh start` (the local npm registry, once per boot).
3. `tools/release/gates.sh` in the background. It is slow (the whole gate set, three e2e suites). A
   failing or flaky gate is re-run alone with `tools/release/gates.sh <gate>`; `--status` lists what
   is missing.
4. Write the caller-visible changes since the last release (removed exports, new refusals, install
   steps) to a file and confirm them with the user. "None." is valid only when nothing a consumer
   sees changed.
5. `tools/release/release.sh --caller-visible <file>`, adding `--push` only when the user asked to
   publish the tag. On failure, read the README's "When it fails": after the first published byte a
   release can only be resumed (`--resume 0.1.N`).
6. Report the version, what was published where, and the RELEASES.md entry.
