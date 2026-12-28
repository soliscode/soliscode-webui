# ADR-0047: releases are published locally only, for now

**Status**: Accepted (owner decision, 2026-10-25; reviewed with !481)
**Issue**: none (an owner instruction: "The /release command should only publish locally for now")

**Amends** [ADR-0043](adr-0043-pinned-releases.md), its record-and-publish steps 3–4: a release no
longer goes to `origin` as part of being made.

## Context

ADR-0043 makes a release in this order: tag the gated commit, commit `Release 0.1.N` (the RELEASES.md
record) directly to `main`, and with `--push` push that commit and then the tag, so no public tag
points at an unrecorded release. The owner wants releases to stay on this machine for now: the
`file://` Maven repository and the local Verdaccio registry, with nothing pushed to GitLab.

Without `--push`, the `Release 0.1.N` commit stays on local `main`, ahead of `origin/main`. That
breaks two things that assume `main` equals `origin/main`: the MR workflow's
`git pull --ff-only`, and the next release's preconditions (`release.sh` refuses a HEAD that is not
on `origin/main`, and refuses to record while `main` has commits `origin/main` lacks).

## Decision

1. `/release` never passes `--push`, and checks before `release.sh` runs that both publish targets
   are local (`WEBUI_MAVEN_REPO` is `file://`; `WEBUI_NPM_REGISTRY` is `http://127.0.0.1:<port>/`).
2. After a release, `.claude/skills/release/park.sh 0.1.N` keeps the `Release 0.1.N` commit on a local
   branch `release/0.1.N` and resets `main` to `origin/main`. It refuses before any reset unless that
   branch holds this release's commit, so the record is never left reachable only from the reflog,
   and a re-run after success is a no-op.
3. The tag `v0.1.N` stays local, on the gated commit, which is already on `origin/main`. The next
   release numbers from the local tags, as before.
4. Until it is published, a release is recorded only on its parked branch. Each parked branch holds
   only its own RELEASES.md entry, because each release appends to `origin/main`'s file.
5. **Publishing later** keeps ADR-0043's order for every parked release, oldest first: merge its
   record into `main`, confirm it is on `origin/main`, then push its tag.

## Alternatives considered

- **Leave the Release commit on local `main`.** Rejected: it breaks `git pull --ff-only` and the next
  release's preconditions, and feature branches cut from `main` would carry it into MRs.
- **Skip the record commit until publishing.** Rejected: `release.sh` writes it as part of recording,
  and the record is the caller-visible notes the release was made with; parking keeps them.
- **Chain parked records on one branch.** Possible, but it needs `release.sh` to append to a branch
  other than `origin/main`. Not worth changing the script while local-only releases are temporary.

## Consequences

- Released artifacts exist only on this machine; other projects on it consume them as before.
- RELEASES.md on `origin/main` lags the local releases until they are published.
- Revisit when releases move to GitLab (ADR-0043 D10); this ADR is then superseded.

## Amendment 2026-12-28: publishing later is on GitHub (ADR-0056, #398)

`origin` is now `github.com/soliscode/soliscode-webui`. The decision stands: a release is made locally and
nothing is pushed. Decision 5's order gains two steps after the tag is pushed: a GitHub release for the tag,
marked as a pre-release (`gh release create v0.1.N --verify-tag --prerelease`), and then its Javadoc
(`scripts/publish-javadoc.sh 0.1.N`). The Javadoc step is only for releases whose tag contains ADR-0056:
`v0.1.3` and earlier get the GitHub release alone. The last consequence, "when
releases move to GitLab", now reads "when #284 and #285 publish to Maven Central and npmjs".
