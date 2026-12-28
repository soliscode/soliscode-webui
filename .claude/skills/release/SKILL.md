---
name: release
description: Cut an alpha framework release (0.1.N, before 1.0, all Maven modules and npm packages in lockstep) with tools/release, published to the LOCAL registries only.
disable-model-invocation: true
---

# Cut a release

Follow `tools/release/README.md`; it is the source of truth and this is the order. Publishing cannot
be undone, so confirm the version and the caller-visible notes with the user before `release.sh`.

**An alpha, always.** The version is `0.1.N`: never 1.0 or later until the user decides it (ADR-0056 D7),
and `release.sh` accepts nothing else.

**Local only, for now.** A release publishes to this machine's `file://` Maven repository and local
Verdaccio registry, and nothing leaves the machine:
- never pass `--push` (it pushes the Release commit to `origin/main` and the tag to GitHub), even if
  asked from inside this skill; pushing is a separate decision the user makes outside it;
- before `release.sh`, check `WEBUI_MAVEN_REPO` is a `file://` URL and `WEBUI_NPM_REGISTRY` is
  `http://127.0.0.1:<port>/`, and stop if either is not (`release.sh` checks only the Maven one).

1. On a clean, up-to-date `main` (`git status`, `git pull --ff-only`).
2. `tools/release/registry.sh start` (the local npm registry, once per boot).
3. `tools/release/gates.sh` in the background. It is slow (the whole gate set, three e2e suites). A
   failing or flaky gate is re-run alone with `tools/release/gates.sh <gate>`; `--status` lists what
   is missing.
   Then the CVE audit of the server's dependencies, which no gate runs (it needs the user's NVD
   key exported as `NVD_API_KEY`, which the profile reads; never pass the key as an argument): `mvn -B -P dependency-audit verify`. A finding of CVSS 7
   or more fails it. Read the log too: the profile tolerates scanner errors (`failOnError=false`, #41), so an
   NVD update or analysis error under BUILD SUCCESS means the audit did not run. Without a key, say so and ask the user whether to release without the audit.
   Then the client's: `pnpm audit:client`, which needs the npm registry and which no gate runs either. An advisory of
   high severity or more fails it: report it and ask the user; don't release past it on your own.
4. Write the caller-visible changes since the last release (removed exports, new refusals, install
   steps) to a file and confirm them with the user. Since T-0395 a task records them in its issue's
   Outcome, so read the Outcome of each issue that
   `python3 -I tools/release/release_lib.py issues <previous tag> HEAD` lists. A parent's Outcome carries
   its child tasks' changes; to check, the squash commit's `Closes #M` lines name the children. "None." is valid only when nothing a consumer
   sees changed.
5. `tools/release/release.sh --caller-visible <file>`, without `--push`. On failure, read the README's "When it fails": after the first published byte a
   release can only be resumed (`--resume 0.1.N`, again without `--push`).
6. **Park the Release commit off `main`.** `release.sh` tags `v0.1.N` on the gated commit, which is
   already on `origin/main`, and then adds a `Release 0.1.N` commit (the RELEASES.md entry) on local
   `main`. Left there, it breaks `soliscode:commit-and-merge`'s `git pull --ff-only` and the next release's
   "HEAD is on origin/main" check. Run `.claude/skills/release/park.sh 0.1.N`: it keeps the commit on
   `release/0.1.N` and resets `main` to `origin/main`, exits before any reset unless that branch holds
   this release's commit, and is safe to re-run. If it refuses, stop and report. The tag stays local;
   the next release still numbers from it.
7. Report the version, the local repository and registry it reached, and the RELEASES.md entry, and
   say what exists only locally: tag `v0.1.N` and branch `release/0.1.N`, plus any earlier parked
   releases (`git branch --list 'release/*'`). Publishing is the user's decision, and ADR-0047's
   order applies to every parked release, oldest first: its RELEASES.md record is merged into
   `origin/main` and confirmed there before its tag is pushed. After the tag, on the user's word, mark the
   GitHub release as an alpha, and only then publish its Javadoc (not for 0.1.3 or earlier, ADR-0056 D6):
   `gh release create v0.1.N --verify-tag --prerelease --title "soliscode-webui 0.1.N" --notes-file <its entry>`,
   then `scripts/publish-javadoc.sh 0.1.N`. If the script ran first, `gh release edit v0.1.N --prerelease`. Each parked branch holds only its own
   entry, so publishing a later release alone would drop the earlier ones from RELEASES.md.
