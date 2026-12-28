# ADR-0043: pinned releases (0.1.N) to a local registry, with a tested path to GitLab

**Status**: Accepted (design gate: 2 rounds + confirmation, stand-in reviewer; amended by
[ADR-0047](adr-0047-releases-published-locally-for-now.md): published locally only, for now; amended by
[ADR-0051](adr-0051-server-build-on-soliscode-parent.md): a release also carries the parent POM its root
names)
**Issue**: [#248](https://github.com/soliscode/soliscode-webui/issues/248)
**Ported from**: `~/aidev/market` T-0263 (`scripts/release/{system-suite,release}.sh`, `RELEASES.md`)
**Keeps**: [ADR-0015](adr-0015-versioning-and-compatibility.md): one lockstep version for every Maven
artifact and `@soliscode/*` package; protocol and metadata versions independent of it.
**Amends**, for now:
- [ADR-0015:21](adr-0015-versioning-and-compatibility.md) and
  [doc 12 §Versioning and releases](../system/12-monorepo-layout.md#versioning-and-releases),
  "`vX.Y.Z` tags trigger the publish pipeline": the order is reversed. A local script proves,
  publishes, *then* tags, because CI minutes are exhausted and the destination is local until D10.
- Doc 12, "release branches `release/x.y`": there is one line, `0.1`, released from `main`. A branch
  is cut only when a fix must ship on an older line.
- Doc 12:110's `package → publish` CI stages and the plan's
  [M8.30](../system/14-implementation-plan.md) ("Release pipeline … tagged v1.0.0") are **not**
  delivered here. This is the local, pre-1.0 mechanism that M8.30's pipeline will eventually drive. The
  gate list (D4) and the consumer checks (D7) are written so CI can run the same scripts.

## Context

Two projects depend on this one, and neither has anything stable to depend on.

| Consumer | What it takes from webui | How it finds it today |
|---|---|---|
| market `admin-ui`, `market-event-feed`, `market-system-tests` | `webui-bom` (import), `webui-datasource-spi`, `webui-common`, `webui-datasource-tck`, `webui-plugin-kafka` (main jar, test scope), the `webui-monolith-app` fat jar (via `dependency:copy`, `admin-ui/pom.xml:262-292`) | `<webui.version>0.1.0-SNAPSHOT</webui.version>` from `~/.m2`. `admin-ui/e2e/stack.sh:74` copies `…/webui-plugin-kafka/0.1.0-SNAPSHOT/…-plugin.jar` by literal path, which exists only because webui's own `install` put it there: no market pom resolves the `plugin` classifier |
| simulator `simulator-admin-ui` | `webui-datasource-spi`, `webui-common` (provided), `webui-datasource-tck`, `webui-plugin-host`, `webui-metadata` (test) | same, after `mvn -P consumer-artifacts install` in `../webui` |
| both, client side | the **built browser shell** | built from whatever branch `~/aidev/webui` has checked out (`admin-ui/e2e/playwright.config.ts:38`; simulator via `webui.dir`) |

Established by `grep -rl -e com.soliscode.webui -e @soliscode/ ~/aidev/{market,simulator}` over
`pom.xml`/`package.json`. **No consumer depends on the nine `@soliscode/*` npm packages today.** They
are released anyway, at the user's direction, so that a consumer, including a non-local one, has a
supported way in. A consumer resolves "whatever was last installed, possibly months old", which
`tools/plugin-template/verify.sh` exists to work around and which #238 showed going green against a
stale copy.

### Facts the design rests on (each with the command that establishes it)

- **The artifact version is not a runtime compatibility key.** Plugin loading compares the manifest
  SPI versions with `HostSpi.VERSION` (0.5.0) and `ACTION_VERSION` (0.1.0), under the rule "same major,
  host minor ≥ plugin minor" (`HostSpi.java:18-51`). Nothing in `server/*/src/main` reads the project
  version (`git grep "build-info\|Implementation-Version\|project.version}" -- 'server/*/src/main'` →
  empty, and there is no resource filtering).
- **108 literal `0.1.0-SNAPSHOT` occurrences in 28 poms**: the root, 26 `<parent>` blocks, and
  sibling-dependency versions (19 in `webui-monolith-app`, 13 in `webui-bom`). Every literal must
  become a property.
- **`webui-bom` has no parent, by design** (`server/webui-bom/pom.xml:6`). It inherits neither
  `revision` nor the flatten plugin.
- **The CI-friendly mechanism resolves on Maven 3.9.14** (design gate probe). A reactor with root
  `${revision}`, a parentless BOM carrying its own `<revision>`, `${project.version}` siblings and
  flatten 1.7.3 `resolveCiFriendliesOnly`, deployed with `-Drevision=0.1.7`, gives
  `<parent><version>0.1.7`. A jar's embedded `META-INF/maven/…/pom.xml` is the flattened file, because
  flatten runs at `process-resources`, before `package`.
- **Flatten keeps property *declarations*.** The deployed root and BOM still contain
  `<revision>0.1.0-SNAPSHOT</revision>`, and deployed child poms keep a literal `${project.version}`
  (probe; market's released `market-1.0.11.pom:40` shows the same). **A text scan of deployed poms is
  therefore the wrong instrument** in both directions. D7 checks resolved models instead.
- **No shade/flatten collision**: every `-plugin` shade execution inherits
  `createDependencyReducedPom=false` (`pom.xml:347`).
- **`pnpm pack` rewrites `workspace:*` to the exact sibling version** and ships **whatever is in
  `dist/`**.
- **Maven offline (`-o`) refuses a `file://` remote repository** ("Cannot access … in offline mode";
  probe), and `deploy` refuses offline too. `tools/plugin-template/verify.sh:58,69` runs `-o`, so any
  check against the staged or released repository runs **online**.
- **A fresh `deploy` writes artifact-level `maven-metadata.xml` listing only the version just
  deployed** (probe). Copying a staging tree over the repository would rewrite every artifact's version
  index to a single version.
- **Jar lookups in scripts use globs** (`tools/e2e-monolith.sh:81`, `tools/run-demo.sh:19`). One
  pre-existing defect sits beside this: after `-P consumer-artifacts install`, the glob can pick the
  `-javadoc.jar`. It is filed separately and is not touched here.
- **The shell's gateway URL and OIDC settings are build-time** (`client/apps/demo/src/swp-env.ts`), and
  the consumers need different ports. So the shell is not a release artifact; the tag is (D9).
- **Verdaccio is not in Homebrew** (`brew info verdaccio` → no formula).

## Decision

### D1. Version line `0.1.N`, from tags

`N` = 1 + the highest `v0.1.<n>` tag; the first release is **0.1.1**. `0.1.0` is the npm packages'
in-tree placeholder and is never published. Day-to-day builds stay at `0.1.0-SNAPSHOT` (Maven) and
`0.1.0` (npm, unpublished).

### D2. Maven: CI-friendly `${revision}` + flatten

- Root: `<version>${revision}</version>` with `<revision>0.1.0-SNAPSHOT</revision>`. Every child
  `<parent><version>` becomes `${revision}`, and every sibling literal becomes `${project.version}`.
- `webui-bom`: its own `<revision>` (same default), `<version>${revision}</version>`, and its own
  flatten execution.
- **The two `revision` defaults are pinned equal** by a check in `tools/release/release_lib.py revision-check`, which
  both `gates.sh` and `release.sh` run.
- `flatten-maven-plugin` 1.7.3, `resolveCiFriendliesOnly`, `updatePomFile=true`, bound to
  `process-resources` and `clean`. `.flattened-pom.xml` is gitignored.
- **`tools/enforcer-selftest/selftest.sh:67` changes to `<version>${revision}</version>`.** A literal
  `0.1.0-SNAPSHOT` parent no longer matches the `${revision}` root by `relativePath`, so Maven would
  silently take a `0.1.0-SNAPSHOT` parent from `~/.m2`, which is exactly the trap the selftest was
  written around (probe: marker `STALE_M2`). Mutation kept: with a parent carrying a *different* rule
  installed in `~/.m2`, the selftest still reads the working tree's rule.

### D3. A release is built once, from the gated commit, and kept

`release.sh` records the commit `C` (on `main`, with evidence for `C^{tree}`) and builds in a detached
worktree of `C` at `~/.soliscode/release/0.1.N/src`:
- `pnpm install --frozen-lockfile`;
- stamp the nine `package.json` versions;
- `pnpm build`;
- `pnpm pack` into `…/0.1.N/npm/`;
- `mvn -Drevision=0.1.N -P consumer-artifacts deploy -DskipTests` into the staging repository
  `…/0.1.N/maven/` (repository id `webui-release-staging-0.1.N`, never reused by consumers).

Once the first byte is published, staging is **kept until the release completes**, so a resume never
rebuilds. Before that point, a failure abandons it (D7, "Two phases").
Building from `C` in a fresh worktree rules out stale `dist/` and `target/` output by construction.
The release build is the first to exercise `-P consumer-artifacts` (javadoc). That fails loudly
rather than silently, so it is acceptable at release time.

### D4. Evidence: every gate, recorded per gate, against a defined input

`tools/release/gates.sh [gate…]` runs the named gates (default: all of `tools/release/gates.list`).
Evidence lives in `$(git rev-parse --git-common-dir)/release-evidence/<tree>/<gate>`, so linked
worktrees share it.

**What "the same input" means, enumerated.** The tree hash covers tracked files only, so `gates.sh`
closes the other inputs that can differ between a gate run and the D3 build:

| input | how it could differ | closed by |
|---|---|---|
| untracked files (e.g. a stray `src/main/*.java`) | compiled by the gate, absent from the worktree | `git status --porcelain --untracked-files=all` must be empty |
| ignored files Vite or Maven read (`.env`, `.env.local`, `.gitignore:24-25`) | read by the gate, absent from the worktree | refuse if `git status --porcelain --ignored` lists anything outside the allowlist below |
| `target/` (incl. IDE-compiled classes: m2e is active here, see `.classpath` ×25) | a non-clean build reuses them | server gates run **`mvn clean …`**, so `target/` is regenerated rather than trusted; this includes `tools/plugin-template/verify.sh`'s working-tree install (`verify.sh:58`), which gains `clean` |
| `node_modules` | working copy not matching the lockfile | `pnpm install --frozen-lockfile --offline` before the first gate |
| the tree moving during a long gate | evidence written for a tree the gate did not run on | tree and cleanliness are compared **before and after** each gate; a mismatch records nothing |
| version and profile | gates run at SNAPSHOT without `consumer-artifacts` | accepted (D3) |

**The ignored-files allowlist** comes from a dry run of `git status --porcelain --ignored` on this
repo's own working copy, not from memory. It has three groups:
- **Build output**, regenerated by the gates: `node_modules`, `target`, `dist`, `.turbo`, `src/gen`,
  `coverage`, `test-results`, `playwright-report`, `.flattened-pom.xml`.
- **IDE and tool metadata**, read by no build: `.idea`, `*.iml`, `.project`, `.classpath`, `.settings`,
  `.vscode`, `.DS_Store`, `.claude/settings.local.json`.
- **`.jqwik-database`**. It *is* an input, but it only replays earlier failures first, so it can make a
  run stricter and never more lenient.

`gates.sh --check-clean` prints what it would refuse. The first implementation step runs it on this
working copy and must find nothing.

The required set, in `gates.list`:

| group | gates |
|---|---|
| server | `mvn clean verify`; `mvn -P license-check clean verify`; `tools/plugin-template/verify.sh`; `tools/enforcer-selftest/selftest.sh` |
| client | `typecheck` `lint` `test` `build` `format:check` `arch` `knip` |
| security | `lint:selftest` `sast` `sast:test` `csp:test` |
| release tooling | `release_lib.py selftest`; `tools/release/lock_selftest.sh` (#255); `client-version:test` (#251) |
| e2e | dev-harness `e2e`, demo `e2e`, demo `e2e:system`; `tools/monolith-jar-selftest.sh` (#250: the jar every e2e suite starts is chosen by its manifest) |

Left out: `dependency-audit` (needs an NVD key) and `audit:client` (driven by advisories, not by the
tree). Evidence is recorded **per gate**, so a known load flake (#224, #235) can be re-run alone.
The evidence then says *each gate passed on this tree*, not *all passed in one run*.

**Operational cost:**
- Each `Release 0.1.N` commit (D8) changes `main`'s tree, which invalidates the evidence of every
  open branch.
- A merge commit's tree equals its branch's tree only when the branch was up to date. Otherwise the
  gates re-run on `main`.

### D5. One config file names both registries

`tools/release/registries.env`, overridable from the environment:

```sh
WEBUI_MAVEN_REPO="${WEBUI_MAVEN_REPO:-file://$HOME/.soliscode/maven-repo}"
WEBUI_NPM_REGISTRY="${WEBUI_NPM_REGISTRY:-http://127.0.0.1:4873/}"
```

The script branches on scheme: `file://` takes the D6 publish path, and `https://` takes D10's.
**Switching is config plus a tested HTTP publish path, not config alone** (D10).

### D6. The local registries

**Maven: a file repository** at `~/.soliscode/maven-repo`, separate from the `~/.m2` cache. Publishing
into it, after D7 passes:
1. a *new* release refuses to start if any `com/soliscode/webui/*/0.1.N/` exists (preflight);
2. copy **only** the `*/0.1.N/` directories from staging, file by file through a temp file and a
   rename. The copy is **idempotent for this release**, so an interrupted publish can be resumed:
   a file already present must be byte-identical to staging, a missing one is copied, and a leftover
   temp file from a copy cut off mid-file is discarded and copied again. Anything else already there
   is a different release, and the copy refuses it;
3. **merge** each artifact's `maven-metadata.xml` rather than overwriting it: add the version, set
   `latest`/`release` and `lastUpdated`, and regenerate its `.md5`/`.sha1`, all written atomically. A
   Python stdlib helper does this, with a selftest over a fixture holding two prior versions.

npm is idempotent the same way: on resume, a version already in the registry is accepted only if its
`dist.shasum` equals the staged tarball's.

**npm: Verdaccio**, pinned **with its transitive dependencies**. A committed `package.json` and
lockfile under `tools/release/verdaccio/` are installed with `--ignore-workspace --frozen-lockfile`.
`pnpm dlx` was rejected because it pins the top level only and resolves the rest fresh whenever the
cache is cold. It is run by `tools/release/registry.sh start|stop|status|selftest`. The config is committed at
`tools/release/verdaccio/config.yaml`; storage, pidfile and log go under `~/.soliscode/verdaccio/`.
- It listens on `127.0.0.1` only, with **no uplinks at all**. A consumer maps only `@soliscode` to it,
  and no public package can stand in for ours.
- `@soliscode/*`: `publish` is open (safe only because of the loopback bind); **`unpublish` is
  explicitly denied**, because an unset `unpublish` falls back to the `publish` ACL.
- A client needs a placeholder `_authToken` for anonymous publish, and `--no-git-checks` because the
  stamped `package.json` files leave the worktree dirty.
- **`registry.sh selftest` proves both refusals.** It starts a **second, throwaway Verdaccio** from the
  *same* committed `config.yaml`, with temporary storage on another loopback port. Against it, a
  throwaway `@soliscode/*` package is published twice, and the second publish must fail; then an
  unpublish is attempted, and it must fail. The ACL is per package pattern, so the probe must sit
  inside the scope. Because unpublish is denied, it must not touch the live registry, where it could
  never be removed. `release.sh` runs it in preflight, so immutability is a checked property of the
  committed config, not a remembered default.

### D7. Prove the release from staging, as each consumer will see it, then publish

Every check runs against the **staged** artifacts, **online**, before anything is published. Each
check exists because of a specific consumer:

1. **Resolved model, every module**: a generated scratch consumer imports `webui-bom:0.1.N`.
   - It declares the modules the BOM manages **without a version**, which proves the BOM at its import
     site.
   - It declares the rest at an explicit `0.1.N`. The BOM manages only 13 of the 26 modules; the rest
     include `webui-plugin-host`, `webui-metadata`, `webui-plugin-kafka` and `webui-monolith-app`, which
     the consumers take. Run `comm` over the BOM's artifactIds and the `<module>` list to see this.
   - `release_lib.py module-sets` computes the two sets from the BOM and the module list, so a module added later
     lands in one of them, with no hand-kept list to drift.

   Run `dependency:list` with only the staging repository added. Assert that every resolved
   `com.soliscode.webui:*` coordinate is `0.1.N`, and that **no** resolved version anywhere contains
   `SNAPSHOT`. This replaces a text scan, which the facts above show is wrong in both directions.
   Whether the BOM *should* manage all 26 is a separate question, left open here.
2. **What market fetches as files**: `dependency:copy` `webui-plugin-kafka:0.1.N:jar:plugin` and
   `webui-monolith-app:0.1.N`. Assert the plugin jar's manifest SPI version, and that every
   `BOOT-INF/lib/webui-*.jar` in the fat jar is `-0.1.N.jar`.
3. **An out-of-repo plugin** (simulator's shape): `tools/plugin-template/verify.sh --released 0.1.N
   --repo <staging url>`. This new mode skips the working-tree install, runs online, and enables the
   template's new `webui-release` profile, which adds the repository from a property. Consumers copy
   that profile, so the recipe itself is under test. It keeps verify.sh's exact executed-test counts
   and the by-name `subscribedRowsBelongToTheScopeAskedFor` check. The default mode (working tree,
   SNAPSHOT) is unchanged, so the gate proves the working tree and the release proves the coordinate.
4. **npm, as a consumer**: a scratch project depending on all nine at `0.1.N`, with the tarballs
   substituted in through `overrides` → `file:`, and peers installed.
   - Assert that each package resolves at `0.1.N` with every `@soliscode/*` dependency exactly
     `0.1.N`.
   - Assert that **every `exports` target exists** (this includes `@soliscode/connection`'s `./worker`).
   - `tsc --noEmit` a file importing every entry point, so a missing runtime dependency or type fails.

**`~/.m2` hygiene.** D3's `deploy` installs module by module, and checks 1–3 resolve into `~/.m2`, so
`0.1.N` lands there from the first module built onward. The script therefore:
1. **arms the purge `trap` at its first line**, before D3, so the guard exists before the state it
   guards (the #229/#231 ordering rule);
2. purges at the **start** of every run too, which covers a `kill -9` that skipped the trap;
3. purges again immediately before the checks, so they resolve only from staging.

The template profile's repository id (`webui-release`) is the one consumers copy; staging uses its
own id (D3).

> **Amended (#292):** the template's repository id is now `webui-plugin-release`. With `webui-release`
> it matched the `~/.m2/settings.xml` repository `docs/consuming` tells consumers to create, and a
> settings repository REPLACES a POM's with the same id, so `--repo` was silently ignored: the check
> resolved from the final repository instead of staging (a false red during a release, measured). The
> released check now also asserts that every `com.soliscode.webui:*:0.1.N` it resolved records the
> template's id in `_remote.repositories` (`release_lib.py resolved-from`), and
> `pack-install-check.sh` does the same for `webui-pack-install`. Measured as well: a settings
> repository is asked BEFORE the POM's, so a distinct id alone would still take 0.1.N from one that
> already held it. A release cannot meet that (`release.sh` refuses a version the final repository
> has), and if it ever does, the assertion fails rather than passing on the wrong artifacts.

**Publish**:
- Maven goes in via D6.
- npm publishes **leaves first**: protocol, expr, layout, theme → connection → data → components →
  settings → app-shell. Any published prefix is then internally resolvable.
- Finally, each package must resolve from the registry at `0.1.N`, and each Maven coordinate from
  the repository.

**Two phases, split at the first published byte.** `…/0.1.N/state` records `C`, its tree, and each
step completed.
- **Before anything is published** (a D3 build failure, any D7 check failure, an interrupt), nothing
  has left the machine. The script **abandons automatically**: it deletes staging and state, and
  purges `~/.m2`. **N may then be reused**, by a fixed commit or the same one, because no consumer can
  have seen it. This is the one exception to "a version is never reused", and it is exact: the
  boundary is the first byte written to either registry. To keep it exact under a `kill -9`, `state`
  records `publishing`, **fsynced, before the first registry write**. A crash between the two then errs
  toward resume-only, never toward reuse. `release.sh --abandon 0.1.N` does the same by hand, and
  refuses once `state` records `publishing`.
- **From the first published byte on**, the release is **resume-only**. `release.sh --resume 0.1.N`
  continues from the recorded step, **using the kept staging and `C`, whatever `main`'s HEAD is now**.
  It never rebuilds, so one version cannot mix bytes from two builds, and a merge after a partial
  publish cannot strand N. A new release refuses to start while a published-but-incomplete release
  exists. Staging is needed only until the release is recorded; after `recorded` nothing reads it, so a crash
  during cleanup resumes too.

**One run at a time.** An exclusive lock in the release home (`mkdir`, with the pid renamed in) covers
the whole run. A lock with no pid yet counts as held. A stale one (its pid gone, or reused by a
process that is not `release.sh`) is taken over under a second, takeover lock, re-checking the pid
inside it and verifying that the lock moved away is the one judged stale. Without that, checking and
renaming are two steps, and a run that took over in between would lose its live lock. A run that never took the lock touches nothing on
exit. Without the lock, a second run's leftover sweep would delete a live run's staging.

### D8. Tag the gated commit, then record

After publishing:
1. Create an annotated tag **`v0.1.N` on `C`**, the commit the evidence and the build are for, so
   "the tag is the released source" (D9) holds literally.
2. Append a section to `RELEASES.md`, newest first, with:
   - the commit;
   - the per-gate evidence summary;
   - the Maven and npm coordinates;
   - the required `--caller-visible <file>` ("None." allowed);
   - the issues merged in **`v0.1.(N-1)..C`**, taken as `#\2` from first-parent merge subjects
     starting `Merge branch 'feat/m(\d+)\.(\d+)-`, and since T-0395 as `#N` from the soliscode
     plugin's squash subjects, `T-NNNN: … (squash of T-NNNN-<slug>)`, and listed with their slugs. The range ends at **`C`**, not `HEAD`: on a
     resume, `HEAD` can hold merges that are not in the release.
3. Commit it as `Release 0.1.N` on `main`. **That commit goes to `main` directly**, as in market; it
   touches `RELEASES.md` only. It is written down because every other change to `main` is a task's
   squash commit (since T-0395; an MR's merge before). Its own preconditions apply on a resume too: on `main`, clean, and up to date with `origin`.
4. With `--push`, in this order, each recorded in `state` as its own step:
   1. rebase the `RELEASES.md` commit onto `origin/main` (it touches only that file);
   2. push it;
   3. only then push the tag.

   A rejected push leaves no public tag pointing at an unrecorded release.


   **Amended by [ADR-0047](adr-0047-releases-published-locally-for-now.md):** for now a release is
   made without `--push`; its record is parked on a local `release/0.1.N` branch and published later,
   oldest first, record before tag.

**Preconditions, each refused with a message:**
- on `main`;
- clean (D4's definition);
- every gate in `gates.list` recorded for `C`'s tree;
- tag absent;
- version absent from both registries;
- no published-but-incomplete release (an unpublished leftover is auto-abandoned, D7);
- `registry.sh selftest` and `release_lib.py revision-check` pass; the registry runs the committed config.

### D9. Consumers: a version-only reference, and the shell from the tag

The recipe lives in the consumer guide,
[`docs/consuming/README.md`](../../consuming/README.md), which today hard-codes `0.1.0-SNAPSHOT`
(line 31) and is updated here. It covers:
- **Maven**: set `<webui.version>0.1.N</webui.version>`, and add the repository through a
  `~/.m2/settings.xml` profile shaped like the template's `webui-release` profile, so the committed POM
  names only a version.
- **npm**: put `@soliscode:registry=…` in `~/.npmrc`. Put `minimumReleaseAgeExclude: ['@soliscode/*']`
  in the consumer's `pnpm-workspace.yaml` or the global pnpm config, **not** `.npmrc`. pnpm 11's
  release-age policy otherwise refuses a version published minutes ago.
- **The shell**: `git -C ~/aidev/webui worktree add --detach ~/.soliscode/webui-src/0.1.N v0.1.N`, then
  point `WEBUI_REPO` / `webui.dir` at it.
- **market's `stack.sh:74`**: following `webui.version` is not enough. It must
  `dependency:copy webui-plugin-kafka:${webui.version}:jar:plugin` itself, because nothing in market
  resolves that classifier today.

CLAUDE.md is updated as well:
- its "Stale local repo" note: in-repo modules still use `install`;
- the plugin-template paragraph (lines 65–67): the template now has a released mode.

Consumer-repo changes are out of scope; they are noted for market and simulator.

### D10. Switching to GitLab: config, two group settings, and a path built then

Set both variables to `https://gitlab.com/api/v4/projects/83231365/packages/{maven,npm}/`, provide a
publish token from the environment, and give consumers the same URLs with a read token (the project is
private). Before the first publish, **two GitLab settings must be changed**, because the defaults
contradict D6:
- **Maven "Allow duplicates" off** (group setting). By default GitLab *appends* files to an existing
  version, which would silently void the immutability D6 provides.
- **npm package forwarding off**. By default an unknown `@soliscode/*` request falls through to
  npmjs.com, the dependency confusion D6 rules out.

Both are GitLab's documented defaults, not yet tested against this project. The HTTP publish path
uses `mvn deploy` / `pnpm publish` directly instead of D6's copy. It **keeps the script's own
existence check** rather than trusting the server, and it is built and tested when the switch happens.
The `@soliscode` scope matching the `soliscode` root namespace (required by GitLab) and token auth can
only be shown by that first real publish.

## Consequences

- A one-time edit across 28 poms, and a gitignored `.flattened-pom.xml` per module.
- A release needs every gate green on one tree and so is slow (full e2e). Per-gate evidence keeps
  one flake from forcing a full re-run.
- `RELEASES.md` is the caller-facing record; `~/.soliscode/` holds the local registries and the kept
  staging.
- **The client's HELLO version** (`ClientInfo.ver`, `session.proto`; #251). It is fixed when
  `@soliscode/connection` is built, and the two builds that produce a released client see different
  inputs. The release build has package.json stamped (D3) but no tag yet; a consumer's build from the
  tag has the tag but the placeholder package.json (D9). So `tools/client-version` takes, in order:
  1. `SC_CLIENT_VERSION` if set: the consumer guide passes it. A value contradicting the single
     release tag on HEAD is refused.
  2. connection's package.json if it is not the placeholder `0.1.0`: the release build.
     `revision-check` asserts the in-tree versions are the placeholder, so a stray bump cannot pose
     as a release.
  3. The single `v0.1.N` tag on a clean HEAD (`git tag --points-at`, not `describe`, which reports the
     newest of two). Two such tags is an error, and `release.sh` refuses to release a commit that is
     already released, so it cannot create that state.
  4. Otherwise `0.1.0-SNAPSHOT`, matching Maven's day-to-day version.

  The root `build` and `typecheck` run through its `--exec` wrapper, which sets the variable for Turbo.
  `turbo.json` declares it, so it is hashed and a tag change cannot replay a stale build.
  `npm-check-staging` asserts that the staged connection tarball carries `"0.1.N"` and no unsubstituted
  `__SC_CLIENT_VERSION__`.

## Alternatives considered

- **Tarballs by path, no registry**: overrides for every transitive `@soliscode/*` in every consumer,
  and no path for a non-local one.
- **`mvn install` into `~/.m2` as the release store** (market's choice): `~/.m2` is a cache mixed with
  every SNAPSHOT ever built, the mechanism behind #238.
- **Reposilite for Maven**: native redeploy refusal and metadata handling, but another server to run.
  The two guarantees it would give (D6.1, D6.3) are one check and one small helper here.
- **Tag the `Release` commit (as market does)**: the tag's tree would then be `C` plus `RELEASES.md`,
  not the tree the evidence and the build are for.
- **A prebuilt shell per release**: ruled out by the build-time `VITE_SWP_URL` and OIDC settings.

## Amendment 2026-12-28: GitHub, and no licence gate of webui's own (ADR-0056, #398)

- **D10 is withdrawn.** The project is on GitHub, and releases do not go to GitLab's registries. A remote
  release goes to Maven Central and npmjs, when #284 and #285 build that path. Until then `release.sh` still
  refuses a Maven repository that is not `file://`.
- **D4's table loses `mvn -P license-check clean verify`.** The parent's licence gate runs in
  `mvn clean verify`, so `gates.list` has no `server-license`. The CVE audit is still not a gate; the
  `release` skill now runs it before `release.sh`.
- **`0.1.N` is also what makes a release an alpha** (ADR-0056 D7).
