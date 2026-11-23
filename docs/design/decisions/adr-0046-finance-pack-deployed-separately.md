# ADR-0046: the finance pack is deployed separately, like any operator pack

**Amended by** [ADR-0048](adr-0048-pack-panel-commands.md) (#299): a contract-2 pack is refused as a
whole by a server that only knows contract 1, so the finance pack from 1.1.0 installs on that release and
later only (D4's N±1 does not hold across that boundary).

**Status**: Accepted (design gate: 2 rounds, stand-in reviewer; round 1: 4 Majors, round 2: all clear,
its Minors folded in; Codex review owed)
**Issue**: [#291](https://gitlab.com/soliscode/soliscode-webui/-/issues/291)
**Release scope**: [16-first-public-release.md](../system/16-first-public-release.md)

**Amends** [ADR-0045](adr-0045-panel-packs-and-metadata-only-panels.md):
- **D1:** there are no longer two delivery models. The compiled-in first-party model is removed, and
  every pack, finance included, is installed into `webui.packs.dir`.
- **D4:** the registry no longer starts with compiled-in entries.
- **D9:** the finance pack's proof is now the loaded path, not only the import restriction.
- **D10 and §S5:** the `firstParty` index list, the version-skew check and the after-mount switch
  path go with the model they served.
- **D11 (§S6, §S7):** the template gate's finance assertion and the schema's built-in pack catalog
  are removed.
- **The Slices table:** S3's first-party seam is superseded.

## Context

ADR-0045 D1 compiled the finance pack into `AppShell` "permanently", for three reasons:
- a compiled-in pack does not depend on the optional `/packs` route;
- its declaration is available synchronously;
- it costs no shared-module chunk.

The owner has now decided otherwise (2026-10-23, #291):

1. **Separation.** Finance stays in this repo as **its own artifact, released in lockstep** (0.1.N).
2. **One model.** The compiled-in first-party model is **removed**.
3. **Install unit.** A **zip of the pack directory**, unzipped into `webui.packs.dir`. It is
   published to **Maven** (`com.soliscode.webui:webui-pack-finance:0.1.N:zip`, managed by the BOM)
   and to **npm** (`@soliscode/pack-finance`).
4. **Scope.** The module is the pack alone. No server plugin, for now.

Its own repository (a separate release cadence), a drop-in archive served unzipped, and classpath
discovery were each discussed and deferred (*Alternatives*).

### Facts the design rests on

Each fact is established by the command or file cited.

- **No release contains packs.** v0.1.1 is the only tag. It has no `packs.ts`, no
  `PacksController` and no `client/packs` in the monolith pom
  (`git show v0.1.1:client/packages/app-shell/src/packs.ts` fails). So removing the compiled-in model
  and the index's `firstParty` list breaks no released shell or server, **provided this lands before
  0.1.2** (D5 states the fallback).
- **The affected sites,** by enumeration, not example.

  **Method:** `git grep -n -i "candle-chart\|finance\|pack-finance\|CheckedInPacks\|FIRST_PARTY\|firstParty\|first-party\|first party\|compiled-in\|compiled in"`
  over everything except the lockfile, ADR-0045/0046, `client/packs/finance` and `RELEASES.md`. That
  gives 95 files. Each was classified:
  - **unaffected:** "financial" in prose; the adapter's and plugins' "compiled in" sources; and the
    "candlestick moved to the finance pack" refusals in `ChartColumns`, `MetadataValidator`,
    `interpreter.ts`, `chart-view.test.ts` and `charts.json`, which stay true;
  - **affected:** the files listed below.

  Step 6 of the implementation re-runs the same grep and reviews every remaining hit.
  - **Shell.** In `app-shell/src/packs.ts`:
    - the eager `pack.json` import (`:24`) and the lazy finance import (`:82`);
    - `FIRST_PARTY_PACKS` (`:79`) and the `firstParty` flag (`:88`);
    - the `createPackRegistry(entries)` parameter;
    - the skew branch (`:163-205`).

    Also:
    - `pack-view.ts:231` and `:318-328`: the `blocked` state and the switch path, and the
      `onSubscribed` guard on `blocked`;
    - `pack-index.ts:23,48-56`;
    - the comments at `vitest.setup.ts:58` and `app-shell.tsx:399`;
    - `app-shell/package.json:29` and `vite.config.ts:25`;
    - tests: `packs.test.ts`; `pack-index.test.ts`; `pack-view.test.ts:221` (the main harness),
      `:499` and `:828-875`; `view-settings.test.ts:127`.
  - **E2E.**
    - `dev-harness/e2e/packs.spec.ts:151-185`: the two finance skew specs, and `skewFinance` at `:131`.
      `holdIndex` at `:112-130` **stays**, because the surviving "loading while held" spec at `:139`
      uses it.
    - `chart.spec.ts:84-120` (the candlestick);
    - `linking.spec.ts:200-212` and `pick-mode.spec.ts:166-185`: both open `panel.candle-chart` as
      the chart-only panel that "emits nothing to follow".
  - **Vectors.** `metadata/vectors/packs/index.json` (`firstParty`).
  - **Server main:**
    - the classpath copy, `webui-monolith-app/pom.xml:207-215`;
    - `ViewTypeConfiguration` (`FIRST_PARTY_PATTERN` at `:31,40,45`; the first-party collision at
      `:66-73`);
    - `PacksController:54-69`;
    - the javadoc at `OperatorPacks:23` and `ViewTypeCatalog:16-19`;
    - `application.yaml:38`.
  - **Server tests:**
    - `ViewTypeConfigurationTest`;
    - `OperatorPacksTest:45-47,95-107`;
    - `PacksHttpIntegrationTest:140`;
    - `PacksIndexShapeTest:34-40`;
    - `PrincipalParamGateTest:30`;
    - `BundledMetadataValidityTest:36` and `MetadataServiceVirtualTableGateTest:19` ("core plus
      first-party" catalogs);
    - `webui-metadata`'s `CheckedInPacks`, used only by `BundledDocumentsTest`.
  - **Schema:**
    - `app-schema/src/catalog.ts`, `scripts/build-schema.mjs`, `src/index.ts`;
    - the CLI's count (`bin/soliscode-app-schema.mjs:4,60`);
    - the package description;
    - `app-schema/turbo.json:9`, a **build** input;
    - `schema.test.ts:353-400`.

    Root `turbo.json:20` is a **test** input and stays, because D8's new test reads the finance
    `pack.json`.
  - **Template gate:** `tools/pack-template/verify.sh:313-314` asserts that `finance.candlestick` is
    in the default schema; `tools/pack-template/README.md:63`. `release.sh:284` also runs this gate.
  - **Tooling:**
    - comments at `.dependency-cruiser.cjs:57-60` and `release_lib.py:327`;
    - `knip.json:13` (`client/packs/*` has no `entry`; with `main` gone it needs one);
    - `release_lib.py` `consumer_pom`/`check-deps` and the npm-consumer checks (D3);
    - the release README `:74`.
  - **Docs:**
    - doc 02, doc 05 `:113`, doc 07 `:18`, doc 11 `:184-192`, doc 12 `:65`, doc 14, doc 16;
    - `components/frontend/app-shell.md:160` and `charts.md`;
    - `features/charts.md` and `features/packs/finance-candlestick.md`;
    - `docs/consuming/README.md:305`;
    - the ADR-0045 passages listed in the header.
- **The skew check is the only late problem, so the switch path becomes dead.**
  - `pack.problem` is assigned only in the first-party loop (`packs.ts:198,203`). Otherwise it is set
    by `add()` inside `applyIndex`, which runs once (`:154`).
  - A view registers its `onChange` only once `viewType()` is defined (`pack-view.ts:120-133`). With no
    compiled-in entries, that is only after the index settles.
  - Listeners run synchronously in `applyIndex` (`:213`), before the `whenSettled` callbacks.

  So the switch path can never fire, **provided `createPackRegistry` loses its `entries`
  parameter** (D6).
- **Bundled documents are validated at boot** (`MetadataService.publishBundled`, `@PostConstruct`).
  `dev-harness.json`'s `panel.candle-chart` is the only bundled `finance.*` use. `demo.json`,
  `demo-system.json`, market and simulator name none.
  - The directory-scanning `BundledDocumentsTest` validates every bundled file, but against
    `CheckedInPacks.SOURCE_ONLY`, which includes finance.
  - `BundledMetadataValidityTest` covers a hard-coded list of three files (`:42,69`).
- **Finance is not built with the preset.**
  - `client/packs/finance/vite.config.ts` is a plain lib build with hand-listed externals, plus
    `tsc --emitDeclarationOnly`.
  - **Running the preset works** (`panelPack({ root: client/packs/finance, outDir: <scratch> })`, run
    by the design gate). It wrote exactly:
    - `pack.json`;
    - `pack-index.json` (`{"bundle":"finance-B79u2Cfy.js","version":"1.0.0"}`);
    - a 9.65 KB `finance-<hash>.js`, with no ECharts copy inside;
    - its map.
  - **Every import is shared.** Finance imports `echarts/core|charts|components|renderers`, all in the
    contract-1 shared set (`vite.mjs:28-38`); `EChartsOption` is type-only.
  - **Its entry fits the loader.** It is a `definePack` default export, the shape
    `operatorLoad`/`checkModule` expect (`packs.ts:145-147, 346-359`).
- **The operator path is complete and tested** (ADR-0045 §S5, #275):
  - `OperatorPacksTest` and `PacksHttpIntegrationTest` cover the server side;
  - the probe and `packs.spec.ts` cover the shell's loader;
  - `tools/e2e-monolith.sh:87-113` builds the probe and installs it into a fresh `webui.packs.dir`
    under the `dev` profile.
  - Operator pack directories must be named by their id (`OperatorPacks.java:101-105`).
- **Release tooling:**
  - **One Maven deploy.** The Maven release is one reactor `deploy` into a `file://` staging
    repository, after `pnpm build` (`release.sh:240-252`).
  - **Publishing copies whatever is staged.** `maven-publish` copies every staged artifact directory
    and reads each one's `maven-metadata.xml` (`release_lib.py:538-574`).
  - **Consumer checks cover reactor modules only.** The Maven consumer check declares only artifacts
    that are both BOM-managed and reactor modules (`consumer_pom`, `release_lib.py:142-170`).
  - **`module-sets` gates nothing.** It refuses a BOM entry that is not a module (`:157-160`), but it
    runs on no release or gate path: only from the CLI (`:740`), and no selftest covers it.

## Decision

### D1. One delivery model: every pack is operator-installed

Every pack is installed into `webui.packs.dir`, and nothing is compiled into `AppShell`. This removes:
- the registration seam;
- the classpath copy;
- the `firstParty` index list;
- the skew check;
- the switch path;
- the schema's built-in catalog.

ADR-0045 D1's principle, *a declaration reaches the client by the same channel as its code*, now
holds by construction. The server reads `pack.json` from the directory that serves the bundle, and
the preset writes both from one build. The skew the check existed for has no path left.

### D2. Finance is built as a third party builds a pack

`client/packs/finance` builds with `@soliscode/panel-sdk/vite` only.
- `tsc --emitDeclarationOnly` goes. Its `dist/` is exactly the install directory: `pack.json`,
  `pack-index.json`, `finance-<hash>.js` and its map.
- `knip.json` gives `client/packs/*` an explicit `entry: ["src/index.ts"]`, as
  `client/fixtures/packs/*` has.

Two rules hold the separation:
- **The existing `packs-use-only-the-public-contract`** dependency rule stays. The preset adds its
  own guard on top: a non-shared import fails the build, transitive imports included.
- **A new rule, `nothing-imports-a-pack`:** no module under `client/packages`, `client/apps` or
  `client/fixtures` may depend on `^(client/packs/|@soliscode/pack-)`.
  - The bare name is included because, once the dependency is gone, a re-added import is recorded
    unresolved, by its bare name (the `.dependency-cruiser.cjs:52-54` situation).
  - It is checked by mutation: re-adding `import '@soliscode/pack-finance/pack.json'` to app-shell
    must turn `pnpm arch` red.

The kit test (#276) stays as it is.

### D3. The artifacts

**The zip.** One top-level folder named by the pack id:
`finance/{pack.json, pack-index.json, finance-<hash>.js, finance-<hash>.js.map}`.

**Maven: `com.soliscode.webui:webui-pack-finance:0.1.N`, packaging `zip`.**
- **Built and deployed by `release.sh`**, from the release build's `client/packs/finance/dist`, into
  the staging repository with `deploy:deploy-file`. `maven-publish` then publishes it with the rest.
- **The pom comes from a checked-in template,** `tools/release/pack-pom.xml`.
  - It carries the same name, url, licenses, scm and developers metadata as the reactor's poms. Doc 16
    G6 needs that for Central; #283 and #284 fill it in.
  - `deploy-file -DpomFile` deploys a pom as it is, without interpolation. So `release.sh` renders the
    template with `$VERSION` first, as it stamps the `package.json` files (`release.sh:242-244`).
  - A check asserts that the staged `webui-pack-finance-<version>.pom` contains no `${`.
- **It is not a reactor module,** so `mvn verify` stays independent of the client build (CLAUDE.md
  gates; ADR-0045 D1).
- **`webui-bom` manages it** with `<type>zip</type>` and `${project.version}`, the BOM's existing
  convention (`webui-bom/pom.xml:29-64`).
- **The release's Maven checks cover it.**
  - Packs stay out of the `managed`/`unmanaged` module sets.
  - `consumer_pom` adds `webui-pack-<id>` with `<type>zip</type>` and **no version**, so it resolves
    through the BOM. `check-deps` expects it there.
  - A wrong type, or a literal version in the BOM entry, then fails the release's consumer check.
  - `module-sets` accepts `webui-pack-<id>` for each `client/packs/<id>`, derived from the directory
    and never hand-listed. It gains selftest cases: a pack is accepted; any other non-module entry
    is refused.

**npm: `@soliscode/pack-finance@0.1.N`**, still one of the lockstep packages.
- `files: ["dist", "pack.json"]`.
- `exports` keeps only `"./pack.json"`. `"."`, `main` and `types` go: nothing imports the module,
  and the bundle's file name is content-hashed.
- `@soliscode/panel-sdk` becomes a devDependency, and so does the `echarts` peer. A package with no
  code pulls in nothing.
- **The release's npm-consumer check identifies packs** by their source directory (`client/packs/*`,
  recorded when the tarballs are made). For each one, it checks that:
  - the tarball's `dist/pack-index.json` names a bundle file present in `dist/`;
  - `dist/pack.json` equals the root `pack.json`.

  The importable-entry checks (`npm-check-installed` on `main`/`types`) skip packs.

**Operator recipes** (`docs/consuming`):
- **Maven: a checked-in install pom,** `docs/consuming/pack-install/pom.xml`, which `docs/consuming`
  shows and links. (#377 moved both: the pom is `docs/user-guide/how-to/pack-install/pom.xml`, and
  the page is [How to install panel packs](../../user-guide/how-to/install-panel-packs.md).)
  - **What it contains:**
    - it imports `webui-bom` at `${webui.version}`;
    - it depends on `webui-pack-finance` with `<type>zip</type>` and no version;
    - it names the release repository through the `webui.release.repo` property (`file://` today,
      then GitLab, then Central; doc 16), under its OWN repository id, `webui-pack-install`. A
      `~/.m2/settings.xml` repository with the same id would replace it and silently ignore the
      property, and `docs/consuming` tells consumers to create a `webui-release` one (found by
      running; #292 fixed the plugin template the same way, and made both checks assert where each
      artifact was resolved from);
    - it pins `maven-dependency-plugin`, because the command's `-DoverWriteReleases` spelling is
      that goal's (`unpack-dependencies`; `mdep.overWriteReleases` belongs to `unpack`, and the wrong
      spelling left a reinstall EMPTY).
  - **Why not `dependency:unpack -Dartifact=…`:** that goal has no `remoteRepositories` parameter
    (only `get` has one), so it would ignore the repository. And its markers would make a re-run of
    the same version skip the unpack.
  - **Install or upgrade, then restart.** Packs are read at boot (doc 11). Remove the old directory
    first, so an upgrade leaves no stale bundles:

    ```bash
    rm -rf /opt/webui/packs/finance
    mvn -f pack-install/pom.xml -Dwebui.version=0.1.N dependency:unpack-dependencies \
        -DincludeTypes=zip -DoutputDirectory=/opt/webui/packs -DoverWriteReleases=true
    ```

    `-DoverWriteReleases=true` makes a reinstall of the same version unpack again, despite the
    markers.
- **npm:**

  ```bash
  rm -rf /opt/webui/packs/finance && mkdir -p /opt/webui/packs/finance
  cp -R node_modules/@soliscode/pack-finance/dist/. /opt/webui/packs/finance/
  ```

### D4. Versions

- **The artifact version (0.1.N)** says which release built the pack.
- **The declaration version** (`pack.json` `version`, `1.0.0` when this was written, `1.1.0` since ADR-0048) is the pack's own. It is what
  `pack-index.json` and `definePack` must equal, which the server and `checkModule` already check.
- **The policy:** install the finance artifact from the **same release** as the monolith, or within
  ADR-0015's N±1. Mismatches beyond the declaration are caught by the contract level (`checkModule`; ADR-0048 redefines the
  number as a feature level within a shared-module generation)
  and by the shims' warning when the shell's copy of a shared module lacks names the pack was built
  against (#275).

### D5. Server

- **`ViewTypeConfiguration`** builds the catalog from the core types plus `OperatorPacks`.
  - `FIRST_PARTY_PATTERN`, the pom's classpath copy and the first-party collision go.
  - The catalog's duplicate-id check goes. `OperatorPacks.packs()` is a map keyed by the directory,
    which must be named by the id, so two packs with one id cannot reach the catalog.
- **`GET /packs/index.json`** returns `{ "operator": [ … ] }`.
  - `metadata/vectors/packs/index.json` loses `firstParty`. `PacksIndexShapeTest` and the TS parser
    follow it.
  - **If 0.1.2 is cut before this lands**, with compiled-in finance:
    - for one release, the server keeps emitting `"firstParty": []`, the parser accepts it absent,
      and the vector pins both;
    - a 0.1.2 shell talking to this server shows its finance panels as a version problem, reading
      "not installed on the server", or, when the pack is installed, "… (installed as an operator
      pack)". That is acceptable under N±1, and the release notes say so.
- **A bundled document never names a pack type.** S5 stated this for the probe. It now applies to
  every pack, because bundled documents are validated at boot and an operator may install none.
  - `panel.candle-chart` leaves `dev-harness.json`.
  - **Enforcement:** `CheckedInPacks` is deleted. The directory-scanning `BundledDocumentsTest`
    validates every bundled file against a **core-only** catalog. Mutation: a bundled `finance.*`
    panel turns it red.
  - `BundledMetadataValidityTest`'s list is derived from the directory too.
- **An example application that uses a pack** (doc 16 G5's market app) is therefore not a
  classpath-bundled profile document. It ships as a document **file** plus a run recipe:
  `--webui.metadata.bundled=file:<app>.json --webui.packs.dir=<dir>`, the #218 mechanism. G5's
  wording ("served by the stock shell entry") is unchanged, and doc 16 states the delivery.
  - **The rule for such documents.** A checked-in document meant to run with packs must still
    publish, so a test validates it against the core types plus the checked-in `client/packs/*`
    declarations, the way D8 composes the schema.
  - **Location.** It lives under `examples/<app>/metadata/`, and `ExampleDocumentsTest`
    (webui-metadata) scans for that, so a new example is covered without being listed. G5's work
    creates it.
  - **Until then,** the test asserts the directory is empty or absent, so it starts covering the
    first file that appears.

### D6. Shell

- **The registry starts empty.** `createPackRegistry` loses its `entries` parameter, which is what
  makes the switch path unreachable (*Facts*).
- **These go:**
  - `FIRST_PARTY_PACKS` and the `firstParty` flag;
  - the skew branch;
  - the switch path and the `blocked` state;
  - the two skew specs;
  - app-shell's dependency on `@soliscode/pack-finance`, and its Vite external.
- **Test harness migration.** The tests that registered packs through `entries` (`pack-view.test.ts`
  `:221`, `:499` and `:828-875`; `view-settings.test.ts:127`) register them the way production does:
  - an `applyIndex` with the declaration;
  - a fake `importBundle` that returns the test module.

  The `:828-875` cases tested skew and the switch, so they are removed rather than migrated.

**What a finance panel now does differently:**
- **It waits for the index** and shows "Loading panel pack…" first, as every operator panel does.
- **It fetches the shared-module chunk** on the first pack mount in a window: 342 KB gzipped, measured
  in #275. A deployment that names no pack pays nothing.
- **It needs the `/packs` route.** ADR-0045 D1's "a compiled-in pack must not depend on an optional
  route" is retired, because there is no compiled-in pack. For a deployment that uses finance, the
  route is required, and doc 11 and `docs/consuming` say so. If the index is unavailable, a finance
  panel shows "pack index unavailable (check the /packs route)".

### D7. Dev and e2e

- **Install.** `tools/e2e-monolith.sh` installs finance as it installs the probe, under the `dev`
  profile:
  - it is built with Turbo before the JVM starts and copied from `dist`;
  - `SC_E2E_SKIP_BUILD` uses the existing `dist` and refuses to start without one.
- **`chart.spec.ts`** publishes `panel.candle-chart` through `POST /dev/metadata/extend`, as the probe
  specs do, and asserts it renders and streams through `/packs`.
- **`linking.spec.ts` and `pick-mode.spec.ts`** need a chart-only panel that "emits nothing to follow".
  They switch to the existing `panel.price-chart`, a core chart with no `linking` block, and assert
  "Price Chart (emits nothing to follow)".
  - A chart's emit set is only its declared `linking.emits` (`panelEmitTypes`, `app-shell.tsx:492`):
    `viewEmitsPanelEvents` is true only for a table view (`interpreter.ts:3448`).
  - So its set is empty, and `inertReasonFor` (`link-candidates.ts:49-50`) gives exactly that reason.
  - Their intersection logic needs one inert source of each kind, not a pack specifically.
- **The probe stays.** It covers what finance does not: the antd font check, the throwing type for
  containment, and the problem states.
- **Running the monolith by hand** with the `dev` profile shows finance only with `WEBUI_PACKS_DIR`
  pointing at an install. The dev-loop docs say so.

### D8. Schema and the template gate

- **`@soliscode/app-schema`'s published schema covers the core view types only.** The catalog
  embedding, its build input and its tests go.
- **A deployment with finance composes its schema:**
  `soliscode-app-schema --pack /opt/webui/packs/finance`. The installed directory holds `pack.json`.
- **A new schema test** composes the schema with `client/packs/finance` and validates a candlestick
  document.
- **`tools/pack-template/verify.sh` step 6** asserts that the CLI schema names the core types and
  `example.list`, and does **not** name `finance.*`. The README follows.

### D9. The release proves the install

A new D7 check in `release.sh`, `pack-install`, runs against staging as a consumer would:
1. **Clean-up first.** A `trap` that kills the JVM and removes the scratch directory is armed
   **before** the JVM starts: the latch-ordering rule.
2. **Unpack by the documented recipe.** Run the install pom (`docs/user-guide/how-to/pack-install/pom.xml`
   since #377) with the exact command its how-to page shows, against staging and into a scratch `webui.packs.dir`.
   - It resolves through the BOM, so a broken BOM entry fails here too.
   - It runs twice, so the reinstall case is covered: the second run must leave a complete
     directory.
3. **Start** the staged monolith jar with **no profile**. That is the shipped default and what a
   consumer runs. After D5 its `dev-harness.json` names no pack, and the dev endpoints are
   `@Profile("dev…")`. It runs on a free port, with that packs directory.
4. **Wait** for `GET /packs/index.json`, polling up to 120 s.
5. **Check the index:** it lists `finance` with its bundle and no problem.
6. **Check the bundle:** `GET /packs/finance/<bundle>` answers 200, `text/javascript`, with `nosniff`.
7. **Stop** the server.

This puts the `docs/consuming` recipe under test, as the plugin template does for the Maven recipe.

### Steps (one slice)

**The slice is not divisible.** Each half alone leaves things worse:
- if finance were installable while still compiled in, installing it would fail the boot
  (`ViewTypeConfiguration:66-73`: an operator id equal to a first-party one);
- removing the compiled-in model without the artifacts would leave finance undeployable.

So it is one MR with steps:
1. this ADR, and the ADR-0045 and doc 16 notes;
2. finance built with the preset, the npm package layout, knip, and the `nothing-imports-a-pack`
   rule (`pnpm-lock.yaml` regenerated when app-shell drops the dependency, since `release.sh:241`
   installs with `--frozen-lockfile`);
3. the server (D5);
4. the shell and e2e (D6, D7);
5. the schema and the template gate (D8), and the docs;
6. the release tooling (D3, D9), then the site grep re-run with every remaining hit reviewed.

## Alternatives considered

- **Keep both models.** Rejected by the owner. It keeps two loading paths, the skew machinery, and
  a first-party/operator collision rule for one pack.
- **Its own repository and release cadence.** Deferred. It needs a compatibility policy across
  framework versions. This ADR's single-path delivery is the prerequisite either way.
- **A drop-in archive** (`webui.packs.dir` serves from inside `*.zip`, like plugin jars). Deferred.
  It gives one file per pack and atomic upgrades, but the boot and serving rules, built and
  mutation-tested for directories, would need an archive version re-reviewed. The zip layout above
  is the same content, so it can come later without changing the artifact.
- **Classpath discovery** (adding a dependency installs the pack). Deferred. The released monolith
  is a `java -jar` executable that ignores extra classpath entries, so it would help only consumers
  who build their own server.
- **A Maven reactor module wrapping the bundle.** Rejected. `mvn verify` would need `pnpm build`
  first.
- **Maven only, or npm only.** Rejected:
  - Maven is where server deployers already are.
  - npm costs nothing extra, since it is already one of the lockstep packages, and it serves
    npm-only deployments and `--pack`.
- **Exempt pack-using bundled profiles from the bundled-document rule.** Rejected. A profile that
  fails to boot without an operator-provisioned directory is the configuration trap the rule exists
  to prevent, and #218's `file:` documents already give an example app a home.

## Consequences

- **One loading path.** The skew problem state, the switch path and the first-party collision rule
  disappear, with their tests. The probe remains the loader's broadest test.
- **Finance proves the third-party path** end to end in the repo: built with the preset, installed,
  served and loaded.
- **A finance deployment must install the pack and route `/packs`.** The first finance panel in a
  window costs the shared-module chunk.
- **Caller-visible, for the release notes:**
  - `finance.candlestick` needs `webui-pack-finance` (or the npm package) installed into
    `webui.packs.dir`, with `/packs` routed, and a restart to install or upgrade;
  - `@soliscode/app-shell` no longer contains it;
  - `@soliscode/pack-finance` has no importable entry;
  - the default schema no longer describes it.

  0.1.1 consumers never had packs, so for them this is all new.
