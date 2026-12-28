---
paths:
  - "tools/release/**"
  - "RELEASES.md"
  - "docs/user-guide/how-to/install-panel-packs.md"
  - "docs/user-guide/how-to/pack-install/**"
  - "docs/user-guide/getting-started/installation.md"
  - "server/webui-bom/**"
---

# Releases (ADR-0043, ADR-0046)

- All Maven modules and npm packages release together as `0.1.N`: every release is an alpha, before 1.0,
  until the user decides otherwise (ADR-0056 D7). How to cut one is in
  `tools/release/README.md`: start the local registries, run `gates.sh`, merge that same tree, then
  `release.sh` (`--push` to publish the tag). The CVE audit (`mvn -P dependency-audit verify`) is no gate of
  `gates.list`, since it needs an NVD key, and neither is `pnpm audit:client`, since advisories drive it and not
  the tree; the `release` skill runs both before `release.sh`.
- Releases go to a local `file://` Maven repository and a local Verdaccio registry today. For
  consumers, moving to Maven Central and npmjs changes only the URLs; the release side is #284 and #285,
  not built (ADR-0056 D8).
- Checks that run inside `release.sh` must be tested in the release's ORDER, not just standalone. In
  #292 a new guard passed every standalone run and would have stopped every release, because the step
  before it fills `~/.m2`. Reproduce the preceding step in miniature before trusting a change.
- A `~/.m2/settings.xml` repository with the same id as a POM's REPLACES it, and settings repositories
  are asked before POM ones. Give every repository a check resolves from its own id, and assert where
  artifacts came from (`release_lib.py resolved-from`) rather than inferring it from a green build.
  On Maven 3.9 that check reads the repository id, not its URL, so a settings repository reusing the
  id still passes it (#293). Maven 3.10 records `<id>-<sha1(url)>` instead, which the check accepts
  only for the URL it is given (#347).
- Each release check has a selftest; keep checks out of shell one-liners. `release_lib.py selftest`
  covers the library; `lock_selftest.sh` covers the release lock; `registry.sh selftest` covers the
  registry's immutability on a throwaway instance. Run the one for what you changed (`/gates` maps
  them).
