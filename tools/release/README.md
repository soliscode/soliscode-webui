# Releases (ADR-0043)

A release is an alpha, `0.1.N` (never 1.0 or later until the user decides it, ADR-0056 D7), for **every** Maven artifact and **every** `@soliscode/*` npm package, built once
from the commit its gates passed on, proven as each consumer will use it **before** anything is
published, then published, tagged `v0.1.N` on that commit, and recorded in [`RELEASES.md`](../../RELEASES.md).
How to *depend* on a release is in [Installation](../../docs/user-guide/getting-started/installation.md); this
page is how to *make* one. The why is [ADR-0043](../../docs/design/decisions/adr-0043-pinned-releases.md).

The Maven artifacts are the reactor's modules plus one **zip per panel pack**
(`webui-pack-<id>`, ADR-0046 D3): `release.sh` zips each `client/packs/<id>/dist` from the same build
(`release_lib.py pack-zip`), renders its pom from [`pack-pom.xml`](pack-pom.xml) (`pack-pom`, which
refuses anything left uninterpolated, because `deploy:deploy-file` publishes a pom as it is) and deploys
it into staging beside the modules. It is not a reactor module, so `mvn verify` never needs the client
build.

The release repository also carries **the parent POM** the root `pom.xml` names
(`com.soliscode:soliscode-parent`, ADR-0051 D6): every released webui POM reaches it through
`webui-parent`, so no consumer resolves a module without it. Only the POM, not `soliscode-build-tools`
(a plugin dependency, which consumers never resolve). Its coordinates are read from the root's
`<parent>` (`release_lib.py parent-gav`), so a parent bump needs no tooling change. `release.sh` deploys
it into staging from `~/.m2`, refusing when it is not there (`parent-pom`), and `maven-publish`
copies it first, its version directory renamed in whole: a later release on the same parent version
accepts exactly the same files, byte-identical, and refuses different bytes or a different file set, before
any module is copied. `maven-metadata.xml` is merged, and never moves `latest`/`release` back.

## Making one

```bash
tools/release/registry.sh start          # the local npm registry, once per boot
tools/release/gates.sh                   # every gate in gates.list, recorded per gate for this tree
echo "None." > /tmp/visible.md           # what a consumer sees differently, or "None."
tools/release/release.sh --caller-visible /tmp/visible.md [--push]
```

`gates.sh` is slow: it is the whole documented gate set, three e2e suites included. A gate that
fails (or flakes, #224/#235) is re-run alone with `tools/release/gates.sh <gate>`, and everything
already recorded for this tree stands. `gates.sh --status` lists what is missing.

Two audits are no gates, since advisories drive them and not the tree. Run both before `release.sh`:
`mvn -B -P dependency-audit verify`, with the NVD key exported as `NVD_API_KEY`, and `pnpm audit:client`. The
`release` skill says how to read them.

It records nothing unless the working copy is **clean**, in the sense `release_lib.py clean` defines:
nothing modified or untracked, and nothing ignored except build output and IDE metadata, since an
ignored `.env` would be read by a gate and absent from the release build. `gates.sh --check-clean`
shows what is in the way.

## Where releases go

[`registries.env`](registries.env), overridable from the environment:

| | local (now) | public (ADR-0056 D8, not built) |
|---|---|---|
| Maven | `file://~/.soliscode/maven-repo`, separate from the `~/.m2` cache | Maven Central (#284) |
| npm | Verdaccio on `127.0.0.1:4873`, pinned in [`verdaccio/`](verdaccio) with its lockfile | npmjs (#285) |

`registry.sh selftest` proves, on a throwaway instance started from the same committed config, that a
version cannot be republished or unpublished, and that nothing outside `@soliscode` can be published.
Without the explicit `unpublish` deny in [`verdaccio/config.yaml`](verdaccio/config.yaml), an unpublish
**succeeds** and the version disappears: the selftest is how that line stays in.

## When it fails

- **Before anything is published** (the build, or any consumer check), the release abandons itself:
  staging is deleted, `~/.m2` is purged of `0.1.N`, and the next run reuses `N`. Nothing left the
  machine.
- **After the first byte is published**, it can only be finished: `release.sh --resume 0.1.N` continues
  from the kept staging (`~/.soliscode/release/0.1.N/`) and the recorded commit, never rebuilding.
- `release.sh --abandon 0.1.N` drops an unpublished one by hand, and refuses a published one.
- An abandoned release keeps its logs in `~/.soliscode/release/failed-<version>-<time>/`. They are not pruned;
  delete old ones by hand.
- **`buf` rate limits.** The release builds from a fresh worktree, so protobuf codegen runs again, and
  it calls the Buf Schema Registry's remote plugins. Unauthenticated calls are rate-limited, and a day
  of builds can exhaust them (`Failure: resource_exhausted: too many requests` in `build-client.log` or
  `build-maven.log`). Nothing is published; wait, or `buf registry login` for a higher limit, then run
  again.
- Every publish step is idempotent **for this release**: on resume, what already reached a registry is
  accepted only if it is byte-identical to staging (npm: the same `dist.shasum`), so an interrupt
  anywhere, mid-file included, resumes. Anything else is a different release and is refused.
- One run at a time: `~/.soliscode/release/.lock`. A lock whose pid is gone, or runs something other
  than `release.sh`, is taken over; one whose pid exists but `ps` cannot describe is held. One with no
  pid is treated as held, so remove it by hand only if no release is running. The takeover is
  serialised by `.lock.takeover`, which an interrupted run releases on exit — except a `kill -9`, or a
  signal in the instant around its `mkdir` (the refusal names the path either way).
  `tools/release/lock_selftest.sh` (a release gate) runs all of this.

## What is checked before publishing, and for whom

| check | the consumer it stands for |
|---|---|
| every module resolves at `0.1.N` through the BOM (or pinned, for the 13 it does not manage), and every panel pack's zip (`webui-pack-<id>:zip`, ADR-0046) through the BOM with no version given, with no SNAPSHOT anywhere in the graph; `module-sets` refuses a BOM that misses a pack or manages anything that is neither a module nor a pack. It resolves into an EMPTY local repository of its own, because `~/.m2`'s copy of the parent would hide one missing from the release, and with an empty user settings file (`-s <settings/>`), because a settings repository (such as the `webui-release` profile the user guide's Installation page recommends) is asked before the POM's. Every webui artifact and the parent POM must then record the check's repository id (`resolved-from … <url> <parent G:A:V>`, which also refuses a parent that Maven Central served; on Maven 3.10, whose record is `<id>-<sha1(url)>`, the id and that URL, #347), and the repository's parent POM must be byte-identical to the one the build used (`check-parent`). It runs against staging, and again against the release repository after publishing, where the parent is compared with staging's copy (ADR-0051 D6). Before publishing, `parent-publishable` refuses a release whose parent version is already in the release repository with other files or bytes, while the release can still be abandoned | every Maven consumer |
| `webui-plugin-kafka:jar:plugin` declares its SPI version; every `webui-*` jar inside `webui-monolith-app` is `0.1.N` | market, which runs both |
| `tools/plugin-template/verify.sh --released`, through the `webui-release` profile consumers copy; every `com.soliscode.webui` artifact it resolved must record that profile's repository id in `_remote.repositories` (`release_lib.py resolved-from`), so a `~/.m2/settings.xml` repository or mirror cannot stand in for staging (#292) | an out-of-repo plugin (simulator's shape) |
| `tools/pack-template/verify.sh --tarballs <staged npm>`: the template installs the staged packages outside the repo, typechecks, passes the pack kit (and the kit's own selftest) and builds through the preset (#276) | an out-of-repo panel pack |
| a scratch project installs every package (twelve: eleven libraries under `client/packages`, with `app-schema` from #277, plus the finance pack under `client/packs`, #274), with every optional peer (#276); every `exports` target exists; importing every entry point typechecks; a pack's `dist/` is an install directory (its `pack-index.json` names a bundle present beside it, its `pack.json` is the declaration) | an npm consumer |
| `tools/release/pack-install-check.sh`: every pack installs from staging by the EXACT recipe of `docs/user-guide/how-to/install-panel-packs.md` (`docs/user-guide/how-to/pack-install/pom.xml`), twice (a reinstall must not leave an empty directory), and the staged UI server, with no profile, lists each in `/packs/index.json` with its bundle and serves it as a module with `nosniff` (ADR-0046 D9); what it resolved must record the install pom's repository id, as above | an operator installing a pack |
