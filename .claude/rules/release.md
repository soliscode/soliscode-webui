---
paths:
  - "tools/release/**"
  - "RELEASES.md"
  - "docs/consuming/**"
  - "server/webui-bom/**"
---

# Releases (ADR-0043, ADR-0046)

- All Maven modules and npm packages release together as `0.1.N`. How to cut one is in
  `tools/release/README.md`: start the local registries, run `gates.sh`, merge that same tree, then
  `release.sh` (`--push` to publish the tag).
- Releases go to a local `file://` Maven repository and a local Verdaccio registry today; moving to
  GitLab changes only the URLs.
- Checks that run inside `release.sh` must be tested in the release's ORDER, not just standalone. In
  #292 a new guard passed every standalone run and would have stopped every release, because the step
  before it fills `~/.m2`. Reproduce the preceding step in miniature before trusting a change.
- A `~/.m2/settings.xml` repository with the same id as a POM's REPLACES it, and settings repositories
  are asked before POM ones. Give every repository a check resolves from its own id, and assert where
  artifacts came from (`release_lib.py resolved-from`) rather than inferring it from a green build.
- Every check that a release rests on lives in `release_lib.py` with a selftest
  (`python3 tools/release/release_lib.py selftest`), not in shell one-liners.
