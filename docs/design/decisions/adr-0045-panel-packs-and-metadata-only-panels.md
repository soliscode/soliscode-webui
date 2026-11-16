# ADR-0045: panel packs, and every panel usable from metadata alone

**Status**: Accepted (design gate: 6 rounds, stand-in reviewer; Codex review owed)
**Issue**: [#270](https://gitlab.com/soliscode/soliscode-webui/-/issues/270)
**Release scope**: [16-first-public-release.md](../system/16-first-public-release.md)
**Amended by** [ADR-0052](adr-0052-declared-core-view-types.md) (#278): a NEW core view type may be declared like a pack type and mount on `PanelContext` only, with `bind` and `config` (D4, D5), and its name is a reserved pack id (D2).
**Amended by** [ADR-0048](adr-0048-pack-panel-commands.md) (#299): a view type may declare command
intents, a pack view may map them to the application's commands, and contract 2's `PanelContext2` adds
`commands` (contracts 1 and 2 are both accepted). It also REDEFINES the contract number (D4, "Version"
below, and the shared-module rule): it is now a feature level within one shared-module generation, not
a major (ADR-0048, "Versioning").

**Amends**
- [ADR-0015](adr-0015-versioning-and-compatibility.md): breaking metadata changes need a major bump
  with dual-version support. This ADR makes two breaking changes inside major 1:
  - it withdraws `custom` and `editor` (D2);
  - it refuses `chartType: "candlestick"` (D9).

  This is a stated **pre-1.0 exception**, under the #72/#73 precedent of un-gated tightening. It
  rests on a checked absence of consumers (see *Facts*), and it ends at the first public release:
  after that, ADR-0015 applies without exception.
- [ADR-0021](adr-0021-dynamic-loadability-hot-deployment.md) Surface 1 P2: P2 stays the Phase 3
  target for hot loading. This ADR adds a **startup** tier that ships first. The `custom` +
  `bundle` naming is replaced by pack-qualified view types (D2). The OQ11 gate, hot reload and the
  registry re-point are unchanged.
- [ADR-0028](adr-0028-panel-settings-menu.md): adds a per-view **declared default** layer beneath the
  cascade (D7). The menu's applicability rule is unchanged, but it becomes data the server can also
  read.

## Context

The first public release (#270) needs three things decided here:

1. **Panel packs.** Loadable sets of panel types for specialised domains, starting with finance.
2. **Candlestick moves into the finance pack**, so the first pack is built on the public contract and
   proves it.
3. **Panels from metadata alone.** For every panel type, core or pack, an application declares:
   - the type;
   - the subscription;
   - the mapping of the data to the panel;
   - its configuration;
   - its default settings.

   It does this without client code, and gets a publish-time refusal for anything that cannot work.

### Facts the design rests on

| Fact | Established by |
|---|---|
| The client dispatches view types with a hard-coded if-chain: `table`, `form`, `chart`, `record`, and the event log (`sc-event-log`, enabled by the app-code prop `builtinEventLog`). Any other type renders *"uses type X, which is not yet supported"*. | `app-shell.tsx:391, 995-1243, 1239`; `apps/demo/src/shell.tsx:187` |
| There is no view registry in code. `customPanels` and `PanelHostProps` exist only in docs. The code's `PanelHost` and `MountedView` (`app-shell/src/panel-host.ts`) are not exported. They reference app-shell-only types (`ViewModel`, `PanelSelection`, `PanelLinkOverlay`, :9-13), and `MountedView` carries `refresh`, `openSearch` and `openColumns` (:36-60). | `components/frontend/app-shell.md:84`; `components/frontend/layout-manager.md:30-40`; `panel-host.ts` |
| The core mounters take far more than a pack would: editing services, row menus and row-inline actions, a remount scope, refresh/search/columns registration (table); a `CommandTracker`, `getCommand`, `mountPortal` (form); `toolbarHost`, `mountPortal` (record). | `app-shell.tsx:1097-1203` |
| Package directions: `@soliscode/settings` depends on `@soliscode/components` (`settings-dialog.tsx:2`). No package may import `app-shell`. Type-only imports count for `no-circular` (`tsPreCompilationDeps: true`). | `settings/package.json`; `.dependency-cruiser.cjs:45-49, 62` |
| A view reads data through `ConnectionClient.subscribe` → `SubscriptionChannel` → `PanelStore`. Decoded values are untyped: decimal → string, timestamp → epoch-micros number. The column type is known only from `SubscribedInfo.schema`. | `connection/src/client.ts:140-223, 353`; `panel-store.ts:72`; `status.ts:77`; `worker-core.ts:2174-2190` |
| The chart stream fans out by `seriesKey`, downsamples with LTTB, and for candlestick uses **update-mode** buffers that upsert by x and skip LTTB. Candlestick is **never** backfilled. | `chart-stream.ts:105-160`; `interpreter.ts:3534, 3546` |
| View `params` are refused on every view type except `record` and `table` ("only a record or table view may declare params"). Charts are re-scoped by **linking** (`consumes … reaction: "resubscribe"`). | `ViewParams.java:255-257`; doc 07 §Panel linking |
| The server validates views in one place, `MetadataValidator` (module `webui-metadata`; `VIEW_TYPES = {table, chart, form, editor, custom, record}`; 1968 of 2000 Checkstyle lines). An unknown type is a publish error. `editor` and `custom` are accepted, and no client renders either. | `MetadataValidator.java:50-51, 818-832` |
| Chart column checks exist only for gauge and pie, and only on source tables. Cartesian columns are unchecked (T9, deferred). | `MetadataValidator.java:1086-1099, 1144-1147, 1161-1165, 1202-1226` |
| Virtual-table output schemas are computed at publish, by `VirtualTableSpecParser.parse` → `VirtualTableCatalog(schemas, …)`, in `MetadataService` (`webui-monolith-app`). They are then **discarded**. `webui-metadata` depends only on `webui-common` and `webui-expr`. | `MetadataService.java:255-282`; `VirtualTableCatalog.java:30-37`; `webui-metadata/pom.xml` |
| Publish has two production callers, both in `MetadataService`: boot (`@PostConstruct publishBundled`, :86) and republish (:169). `MetadataRepository` builds its own validator (:22), and `MetadataService` builds the repository inline (:57). About 20 test and vector classes call `new MetadataValidator().validate(json)` directly (e.g. `ChartsVectorTest`, `BundledDocumentsTest`, `BundledMetadataValidityTest`). The SessionClaims comment (`MetadataService.java:58-67`) records why a boot-time input must be constructor-injected. | file:line as given |
| Only the UI server validates metadata: `webui-adapter-app` has no `MetadataValidator` or `MetadataRepository` use. | `grep -rln MetadataValidator server/webui-adapter-app/src/main` (none) |
| `mvn verify` does not build the client. | root `pom.xml:768-771` |
| Chart backfill (`historySource`) is **derived** client-side, not a doc 07 field: the series key must be the aggregate's single group-by, and x and every y must be `last` outputs. A `seriesKey` bound to a missing column still renders (falls back to the row key), and a `string` y column renders through `Number(raw)`. | `interpreter.ts` `historySourceOf`, `chartHistoryBinding`; `chart-stream.ts:436-447` |
| The consumer documents (`market-admin-dev/prod.json`, `simulator-admin.json`, metadataVersion 1.18) declare no charts and no settings. | design gate round 2 |
| `custom` is the placeholder view type in shared vectors: 26 uses in `panels.json`, 38 in `actions-framework/actions.json`, 2 in `pins.json`. It is also used in about 45 Java tests and some client tests. No bundled document uses `custom` or `editor`. | `grep -c` over `metadata/vectors`, `server/*/src/test` |
| `metadata/vectors/charts/charts.json:210` pins "candlestick accepted". Candlestick's only document use is `dev-harness.json:670-694`, and the consumer projects (`~/aidev/market`, `~/aidev/simulator`) do not use it. Its volume pane is woven into `chart-options.ts:258-425`, `chart-stream.ts:106-211, 248-320, 513-527` and `solis-chart.tsx:545-570`. Its colours are `echarts-theme.ts:33, 59, 136`. | file:line as given; `grep -rl candlestick ~/aidev/market ~/aidev/simulator` (none) |
| Settings cascade (`effective(id, ctx)` ends at `decl.default`, `settings-service.ts:371-390`; the panel header binds `{appId, panelId}` with no `viewId`, `panel-header-bar.tsx:127`): `view → panel → app → global → declaration.default`. Reserved setting prefixes: `chrome.`, `theme.`, `dialog.`, `sound.` (`action:` is a pin-id prefix, `ChromePins.java:29`, and cannot collide with `<packId>.*`). The server does not check a declaration's `default` against its type or bounds. Which settings a view type consumes is the client-only map `CONSUMED_BY_VIEW_TYPE`. | `settings/src/types.ts:1-14`; `MetadataValidator.java:143-144`; `MetadataValidator.java:1378-1404`; `view-settings.ts:37` |
| The CSP test asserts `script-src` is exactly `['self']`. An inline import map would need a hash, and browsers do not load an import map from `src`. In dev and e2e the shell (:5173/:4173) and the UI server (:8080) are different origins with no proxy. In production a reverse proxy fronts both (doc 11). | `csp.test.mjs:100-122`; `client/apps/*/vite.config.ts`; `csp.mjs:10, 83-84` |

## Decision

### D1. A pack is a declaration, a bundle, and an operator's choice to install it

> **Amended by [ADR-0046](adr-0046-finance-pack-deployed-separately.md) (#291):** the compiled-in
> first-party model below is removed. Every pack, finance included, is operator-installed. Every
> first-party passage in this ADR is superseded the same way:
> - this section;
> - D4 (the registry's compiled-in entries);
> - D9 (the proof);
> - D10 and §S5 (the `firstParty` index, the skew check, the switch path);
> - D11 §S6 (the template gate's finance assertion) and §S7 (the built-in schema catalog);
> - S3's row in the Slices table.

A **panel pack** has two parts that come from different builds.

- **`pack.json`, the declaration.**
  - Checked into the pack's source.
  - Holds: id, version, contract major, view types, slots, options, settings (D3).
  - Has no content hash. It is the only input publish validates against. The server reads
    `pack-index.json` only to serve the bundle (D10).
- **The bundle.** The content-hashed ES module and its assets, produced by the client build. The
  build also writes `pack-index.json`, which names the bundle file and the version it was built
  from.

**Two delivery models, one per kind of pack.** A pack's declaration always reaches the client by the
**same channel as its code**, so the two cannot come from different builds.

- **First-party packs (finance) are compiled into `AppShell`**, permanently.
  - **Registration.** The seam imports each first-party pack's small `pack.json` **eagerly**, so
    `interpret()` and the D8 check have the declaration synchronously. Only the pack's **mount code**
    is a lazy `import()` chunk. The chunk loads only when the active metadata uses one of the pack's
    types, so a shell that never names `finance.*` pays nothing for the code.
  - **A chunk that fails to load** (for example, a hashed chunk answering 404 after a redeploy) leaves
    that pack's types in the problem state, exactly as a failed operator bundle does (D10).
  - **Server-side declaration.** The server reads the same checked-in file from the monolith's
    classpath: the Maven build copies `client/packs/<id>/pack.json` into resources, so the server
    boots without a client build.
  - **Version agreement is checked, not assumed.** A consumer builds its shell from npm and runs the
    server from Maven at versions it pins, and ADR-0015's N±1 allows mixed versions mid-rollout. So
    `/packs/index.json` also lists each first-party pack's id and declaration version, with no bundle
    path. The shell compares them with its compiled-in copies.
    - **The index disagrees:** that pack's types switch to the problem state, naming both versions,
      because the server validated against one declaration and the client would render against
      another. Panels already mounted switch when the index arrives; that is stated, not avoided,
      because first-party panels do not wait for the index.
    - **The index fails or is not routed:** this is the normal state for a deployment with no
      operator packs whose proxy never gained `/packs`. The check is **skipped and logged once**, and
      first-party panels keep rendering. A compiled-in pack must not depend on an optional route.
      Only a **successful** index that disagrees produces the problem state.
  - **The registration seam is new code.** `customPanels` exists only in docs today; the seam is
    built in S3.
  - **Listed in `/packs/index.json` for the version check only.** The loader never imports a bundle
    for an id already registered.
- **Operator-installed packs are loaded at startup** from `webui.packs.dir` (D10). The server parses
  each declaration at boot. `/packs/index.json` carries that **parsed declaration in full**, the same
  object publish validated against, beside the bundle path. The client's D8 check, option defaults,
  settings registration and feed all read it.

An operator pack whose id equals a first-party pack's, or another operator pack's, is a boot failure
naming both. A missing operator bundle is a client-side problem state (D10), never a boot failure.

**What proves what.** For the finance pack, the public-contract proof is the **import restriction**
(D9). The **loaded** path is proven by the S5 probe pack and its browser spec (D10). The S6 template
proves that an out-of-repo pack builds and passes the kit.

**Trust.** It is the same as a server plugin's: operator-vetted placement (doc 09, ADR-0009). **A
pack is not a sandbox**: it is code in the page. The contract's limits (D4) are API discipline, not
a security boundary.

**No server code.** A domain that needs server computation ships a data-source plugin, or later a
`TRANSFORM`.

### D2. Naming

**Core view types** are unqualified.

**Pack view types** are `<packId>.<name>`.
- Both parts match `[a-z][a-z0-9-]*`.
- A pack id may not be:
  - a core view type;
  - a reserved setting prefix (`chrome`, `theme`, `dialog`, `sound`);
  - another installed pack's id.
- Settings a pack declares are named `<packId>.*`.
- An app's `settings[]` may not declare an id under an installed pack's prefix.

All of these are boot or publish errors.

**`custom` and `editor` are withdrawn** from the server's accepted types. Publish must not accept a
type no client renders. `custom` returns as a pack-qualified type with a runtime `bundle` source
when ADR-0021 Phase 3 builds hot loading.

The ~66 vector uses and ~45 test uses of `custom` as a placeholder type are migrated in the same
change, **S3**, to a minimal `table` view over a fixture table. `table` is a core type at every
version, so no vector's `metadataVersion` moves and no client vector test needs pack support. Each
migrated vector's expectation is re-verified, not assumed, because a `table` view brings table-view
rules a `custom` one did not.

### D3. The declaration says everything publish needs; the server never runs pack code

```json
{
  "id": "finance",
  "version": "1.0.0",
  "contract": 1,
  "viewTypes": [
    {
      "name": "candlestick",
      "title": "Candlestick",
      "data": {
        "mode": "series",
        "x": "time",
        "seriesKey": "series",
        "upsert": "byX",
        "downsample": "none"
      },
      "slots": {
        "time":   { "types": ["timestamp", "int64"], "required": true },
        "open":   { "types": ["int64", "float64", "decimal"], "required": true },
        "high":   { "types": ["int64", "float64", "decimal"], "required": true },
        "low":    { "types": ["int64", "float64", "decimal"], "required": true },
        "close":  { "types": ["int64", "float64", "decimal"], "required": true },
        "volume": { "types": ["int64", "float64", "decimal"], "required": false },
        "series": { "types": ["string"], "required": false }
      },
      "options": [
        { "id": "historyDepth", "type": "integer", "default": 500, "minimum": 1, "maximum": 10000 },
        { "id": "volumePane",   "type": "boolean", "default": true }
      ],
      "settings": [
        { "id": "finance.candlestick.upColor",   "type": "color", "scopes": ["global", "app", "panel"] },
        { "id": "finance.candlestick.downColor", "type": "color", "scopes": ["global", "app", "panel"] }
      ]
    }
  ]
}
```

**Slots** are the data a panel needs.
- A slot lists the column types it accepts and whether it is required.
- The application maps columns to slots (D5).
- The pack reads slots, **never column names**: the shell applies the mapping.

**Options** are configuration. They use the setting-declaration vocabulary (`string`, `integer`,
`number`, `boolean`, `enum` with `values`, `color`), flat, with no nesting in contract 1. That is one
vocabulary, with one shared fixture (D6), and no schema engine on the publish path.

**Settings** are user-adjustable values the type consumes. The shell lists them in the panel's
settings menu (ADR-0028).

**`data`** tells the shell which feed to build. The shell owns the subscription and the feed. The
pack only reads.

- **`mode: "rows"`** is a keyed window over the bound table, the table and record shape. Its
  **declaration** fields (fixed by the pack, not app options) are `window` (row cap, default 1000)
  and an optional `sort` naming a slot, ascending or descending.
- **`mode: "series"`** is a history buffer per series, the chart shape.
  - `x` names the slot that orders points. It must be `timestamp` or numeric.
  - `seriesKey`, optional, names the slot that fans rows out into series.
  - `upsert` is `"append"` (each row is a new point) or `"byX"` (a row with an existing x replaces
    that point, as candlestick bars do).
  - `downsample` is `"lttb"` or `"none"`. `byX` requires `"none"`, matching today's update-mode
    buffers.
  - Depth is the `historyDepth` option when declared.
  - **Backfill** is not declared by the pack. The shell backfills under today's derived rule
    (`interpreter.ts` `chartHistoryBinding`/`historySourceOf`), applied to slots:
    - the bound table is a `last(by:)` aggregate;
    - the `seriesKey` slot is bound to its single group-by column;
    - the `x` slot and every numeric slot are bound to `last` outputs;
    - `upsert` is `append`.

    Anything else is not backfilled. That includes a series with no `seriesKey` slot, and every
    `byX` series, which is today's candlestick behaviour, stated rather than inherited.

    *(As built in #273: no pack series is backfilled yet. The first pack series, the finance
    candlestick, is `byX` and never backfills under this rule; the backfill path lands with the first
    `append` pack type that needs it, and `SeriesData` documents the absence.)*

### D4. The contract package and the registry

**`@soliscode/panel-sdk`** sits **above** `components`, `settings` and `theme`, and **below**
`app-shell`. Nothing under it imports it, so no cycle is possible. It exports:

```ts
export interface PanelContext {
  readonly data: RowsData | SeriesData;        // by D3 mode; read BY SLOT NAME
  readonly options: Readonly<Record<string, OptionValue>>;  // validated, defaults applied
  readonly settings: SettingsAccessor;         // re-exported from @soliscode/settings
  readonly theme: PanelTheme;                  // tokens incl. up/down colours; onChange
  readonly visibility: { visible: boolean; onChange(cb: (v: boolean) => void): Unsubscribe };
  readonly regionLabel: RegionLabelAccessor;
  readonly selection: { report(row: SlotRow | null): void };  // linking is wired by the shell
  render(node: ReactNode): void;                // into the shell's ONE React tree (portal seam, #49)
  reportProblem(p: PanelProblem): void;
}
export interface RowsData {
  rows(): readonly SlotRow[]; total(): number; onChange(cb: () => void): Unsubscribe;
}
export interface SeriesData {
  series(): ReadonlyMap<string, SeriesPoints>; onChange(cb: () => void): Unsubscribe;
}
export interface SlotRow {
  get(slot: string): SlotValue | undefined;
  num(slot: string): number | undefined;        // decimal string → number, for display only
  time(slot: string): Date | undefined;         // epoch micros → Date
}
export type MountPanel = (element: HTMLElement, ctx: PanelContext) => PanelInstance;
export interface PanelInstance { dispose(): void; readopt?(ctx: PanelContext): 'adopted' | 'needs-reload'; }
export function definePack(p: { id: string; version: string; contract: 1; views: Record<string, MountPanel> }): PackModule;
```

**Imperative mounts.** The existing views are already imperative, and a mount function has no
props/reconciler coupling to version.

**React UI goes through `ctx.render`, never a pack-owned `createRoot`.** React context does not cross
a separate root, even with one React instance. A pack's own root would therefore see none of the
shell's providers: its antd components would ignore the shell's `ConfigProvider` (theme, density,
locale) and look wrong beside core panels. `ctx.render` is backed by the existing `MountPortal` seam
(`app-shell/src/portal-mount.ts`, #49), which `createPortal`s the node into a host inside `element`,
within the shell's tree. That is how the core form and notification views render today. A pack that
draws without React, such as a raw ECharts canvas, uses `element` directly. The kit (D11) fails a
pack that calls `createRoot`.

**Containment.** `ctx.render` puts pack code inside the shell's **single** React tree. Every portal
entry renders from one place (`app-shell.tsx:6436`), and the client has **no error boundary
anywhere**. In React 19, an uncaught render error unmounts the root, so one throwing pack would blank
every panel and the chrome. The same is already true today for the core form and notification views.
So:

- **Render throws.** The shell wraps **every** portal entry, core and pack, in its own error
  boundary. A caught error becomes **that** panel's problem state, naming the pack (if any) and the
  view. This also closes the existing exposure of the form and notification views.
  - **Recovery.** Each boundary is keyed per mount instance. A panel reload (O8 `requestReload`, the
    reload badge) remounts with a fresh boundary, so an error state does not survive until a page
    reload.
  - **Its own test, in S3.** A component test has the compiled-in test pack throw on render, and the
    boundary's mutation (remove it, and the test goes red) runs in S3. The boundary is then guarded
    before the S5 browser spec exists.
- **Mount throws.** A throw from the imperative `MountPanel` call itself is caught by the registry
  and becomes the same problem state.
- **What boundaries do not catch:** errors in event handlers, effects after commit, or async
  callbacks. Those reach the panel only through `ctx.reportProblem`. The SDK documents this, and the
  kit's fake context records `reportProblem` calls.

**What the contract is versioned against.** It is *not* "independent of React": D10 shares the
shell's React, react-dom, antd and ECharts instances. **The shared-module set and its majors are
part of contract 1.** A React, antd or ECharts major bump in the shell is a contract major.

**One registry; two levels of context.** *(As built in #273: pack types go through the registry
(`packs.ts`, `pack-view.ts`) and receive only `PanelContext`; the core types keep their existing
dispatch in `mountViewContent`. Converting that dispatch would add risk and no capability, since, as
below, the core views prove nothing about the public contract either way.)* `mountViewContent`'s
if-chain becomes a registry keyed by view type.
- Pack types receive **only** `PanelContext`.
- The existing core types (`table`, `form`, `record`, `chart`) register with an **internal**
  `CoreContext extends PanelContext`, which carries what their mounters take today (editing, row
  menus, portals, tracker, toolbar host, refresh/search/columns). `CoreContext` is not exported and
  not contract.
- So the existing core views do **not** prove the public contract, and this ADR does not claim they
  do.
- The proof comes from the code that may use **only** `PanelContext`:
  - the finance pack (D9);
  - the **new core view types** this release adds (KPI tile, Markdown panel). They are written on the
    public contract as a rule.

**`PanelHost` and `MountedView` stay in `app-shell`** as the internal types behind `CoreContext`. The
public types are new and smaller, so no app-shell-only type leaks into the SDK.

**Version.** `contract` is a major. A pack built for another major is not mounted (D10).

### D5. A pack view's metadata

```json
{
  "id": "panel.bars",
  "title": "Bars",
  "view": {
    "type": "finance.candlestick",
    "table": "ohlc-bars",
    "bind": { "time": "barStart", "open": "o", "high": "h", "low": "l", "close": "c", "volume": "v", "series": "symbol" },
    "config": { "historyDepth": 1000 },
    "settingDefaults": { "finance.candlestick.upColor": "#1a9850" },
    "linking": { "consumes": [ { "type": "fdc3.instrument", "reaction": "resubscribe", "fields": { "symbol": "id.ticker" } } ] }
  }
}
```

**The subscription** is `table`, plus linking for re-scoping, exactly as for `chart` today. **Pack
views may not declare `params` in this release**, nor a `highlight` consume (the contract has no
way to deliver an applied selection to a pack; refused at publish since #273). Today only `table` and `record` may
(`ViewParams.java:255-257`). Extending params to series views would need ADR-0035 §4's re-scope
semantics for a history buffer, which is its own amendment.

**The rest of the view:**
- `bind` maps slot → column.
- `config` sets options.
- `settingDefaults` sets defaults (D7).

**Core view types keep their existing config shape** (`xAxis.column`, `series[].column`,
`gauge.column`, `pie.category`, …). Their slots and accepted types are enumerated in the shared
fixture (D6) in those terms. *Alternative rejected below.*

### D6. One validation rule, one place, with its inputs passed in, and one fixture for both languages

`MetadataValidator` stays the only server gate. It gains a **`ValidationInputs`**, made of:
- the **`ViewTypeCatalog`**: core types plus every installed pack's declaration;
- the **virtual-table output schemas**: the `VirtualTableCatalog` that `MetadataService` already
  builds, now kept instead of discarded.

**How the inputs arrive.** They arrive at two different times, by two different routes.

- **The view-type catalog is per boot, constructor-injected.**
  - It is a bean built from the core types, the classpath declarations and `webui.packs.dir`.
  - `MetadataService`'s constructor takes it, beside `SessionClaims`. That is the
    `MetadataService.java:58-67` precedent: an `@PostConstruct` publish cannot depend on accessor
    order.
  - *(As built in #273: `MetadataService` carries it into each publish inside `ValidationInputs`, beside
    the virtual schemas, so the repository needs no constructor change.)*
  - The direct constructions to update are `MetadataServiceVirtualTableGateTest` (×5),
    `PrincipalParamGateTest` (×2), `MetadataRepositoryTest:19` and `SearchableColumnsTest:43`.
- **The virtual schemas are per publish, passed per call.** `MetadataRepository.publish(json,
  virtualSchemas)` **requires** them. It has no single-argument overload, so no production caller
  can skip them.
- **Tests that call the validator directly** call `validate(json, ValidationInputs.SOURCE_ONLY)`, or
  the one-argument `validate(json)`, which means exactly that (kept so ~20 test classes need no edit;
  the scan below covers both, since neither is reachable from main code but through a constructed
  validator).
  - `SOURCE_ONLY` skips the virtual-table checks.
  - Its catalog is the core types plus every **checked-in** declaration, loaded by path from
    `client/packs/*/pack.json` through a test helper. `webui-metadata` cannot see the monolith's
    classpath copy, and `BundledDocumentsTest` must still pass once `dev-harness.json` names
    `finance.candlestick`.
  - It is **test-only**: no main-source caller, asserted by a test that scans for one (the #215
    shape).

**What publish refuses.** One `MetadataError` per problem, naming the slot or option and the column.

1. A view type that is neither core nor installed.
2. For a pack type:
   - a required slot unbound;
   - a `bind` key that is not a slot;
   - a bound column the table does not have;
   - a column type the slot does not accept;
   - an unknown `config` key, or a value outside its option;
   - a `settingDefaults` entry the type does not consume, or whose value fails its declaration (D7).
3. For the core chart types, column existence and type per the enumerated core slots, on source
   **and virtual** tables. This closes T9 and gauge/pie's virtual-table skip.

   This **does** refuse some documents that render today: a `seriesKey` bound to a missing column
   (it falls back to one series per row), and a `string` x or y column holding numeric text (the
   client converts both with `Number()`); a `timestamp` y column likewise. All are refused
   **un-gated**. The justification is that no known document uses either. The check
   covered every chart in `demo.json`, `dev-harness.json` and `demo-system.json` (design gate round
   1) and the consumer documents, which have no charts (round 2).

The new rules live in helper classes (`ChartColumns` since #272, pack bindings in S3), as `ViewParams`
and `ChromePins` do, because
the validator is at its Checkstyle file-length cap.

**Shared fixtures.** CLAUDE.md §Cross-language drift fixtures applies: each rule exists once per
language, pinned by one fixture both sides run.
- **`metadata/vectors/packs/`** holds pack declarations (valid and invalid) and views against them.
  It records the server publish expectation and the client's runtime check expectation (D8), and the
  Java and TS manifest parsers both run it.
- **`metadata/vectors/setting-values/`** holds declaration × value → valid or invalid. It covers
  `color`, bounds and `values`, run by Java (D7) and by `settings-service.ts`.
- **`metadata/vectors/view-types/`** holds the core types' enumerated slots and accepted types, and
  the settings each core view type consumes (today's `CONSUMED_BY_VIEW_TYPE`).
- The charts vector format gains a **`virtualSchemas`** field, so the virtual-table chart rules are
  pinned in `webui-metadata`, which cannot compute those schemas itself.

**Placement checklist.**
- **Inputs:** all present (above).
- **Failure:** a publish refusal.
- **Consumers:**
  - boot: the server does not start, as for a broken virtual table today;
  - republish: refused, and the previous version stays active;
  - tests: through `SOURCE_ONLY` or full inputs.
- **Boot path:** yes, deliberately. A bundled application naming an uninstalled pack is a
  deployment error. It needs only the declaration, never a client build (D1).
- **Frequency:** every publish.
- **Not a second gate:** nothing is duplicated in `MetadataService`. The client interpreter stays
  lenient (ADR-0015), and D8 is the runtime check, pinned by the same fixture.

**Version.** Pack types, `bind` and `settingDefaults` require **metadataVersion 1.22**. The
core-chart tightening (3) and the withdrawals (D2, D9) are un-gated, under the amendment of ADR-0015
above.

### D7. Setting values are checked against their declaration, everywhere

A declaration comes from:
- an app's `settings[]`;
- the framework, for core view types (`metadata/vectors/view-types/`);
- a pack's declaration.

Its `default`, and every `settingDefaults` value, are checked at publish by the `setting-values`
rules. That closes the existing gap that `settings[].default` is not checked. The
`settings[].default` check ships in S1 (#271). The `settingDefaults` check ships **in the same slice**
as `settingDefaults` itself (S3), never after it inside the same minor.

**Precedence.** The cascade becomes:

`view → panel → app → global → view's settingDefaults → declaration.default`

A view's declared default sits **beneath every user-set scope**: a default is the author's starting
point, not an override of the user. The shell resolves it per leaf view, as the cascade already does
for the view scope.

**Two views in one panel** that declare different `settingDefaults` for the same id are refused at
publish. The declared default is therefore keyed by **panel**, so both resolving contexts find it:
- the view context (`{appId, panelId, viewId}`);
- the panel header and settings menu (`{appId, panelId}`, `panel-header-bar.tsx:127`).

It joins `effective()` just above `decl.default` (`settings-service.ts:371-390`). Watchers re-fire
when a republish changes it.

**Because the default is keyed by panel, it applies to every view in that panel that consumes the
setting**, including a sibling view that declares none. That is intended: the panel settings menu
shows one value per setting for the whole panel (ADR-0028), so one default per panel is the only
behaviour the menu can display truthfully.

### D8. What only runtime can see is reported in the panel

On **every** `SUBSCRIBED`, the shell checks the bound columns against `SubscribedInfo.schema`. That
covers:
- the first subscribe;
- a gap re-snapshot;
- a schema change, which takes the #45 `requestReload` path.

A linking `resubscribe` is a SUBSCRIBE_UPDATE on the same subscription and brings no new SUBSCRIBED
(`ResumableSession.onSubscribeUpdate`, #273 reconnaissance); it cannot change the schema either, so
there is nothing for the check to see there.

The check uses the `packs` fixture rules. A mismatch, a pack that failed to load (D10), and any
`reportProblem` from a pack all render the framework's **panel problem state**. It names the slot,
the column and what was expected, and is never a blank or broken panel. It also replaces today's
"not yet supported" text.

The kit's (D11) "missing slot is reported, not thrown" case is **defence in depth**: the pre-check
means a pack should never see it.

### D9. Candlestick moves to the finance pack

**What changes.**
- `finance.candlestick` replaces `chart` with `chartType: "candlestick"`.
- Core removes, on both sides:
  - the `CHART_TYPES` entries;
  - the `ohlc`/`volume` series binding;
  - the volume pane;
  - the OHLC stream feed;
  - the theme's candlestick colours, which become pack settings (D3) with token defaults.
- Publish refuses `chartType: "candlestick"` at every version, with *"moved to the finance pack: use
  type finance.candlestick"*, under the ADR-0015 amendment above.
- The `charts.json` vector flips to server-invalid / client `unsupportedChartType`.
- An older client meeting a new document is not a case: the old client has no pack type and shows
  its "not yet supported" text, ADR-0015's lenient path.

**The rule that makes it a proof.** The pack may import only `@soliscode/panel-sdk` and the shared
modules (D10), enforced by a new dependency-cruiser rule. A chart building block the pack needs that
is not SDK API is a **contract gap**, fixed by making it SDK API, never by a private import. The
volume pane is the expected first gap.

*(As built in #274: the volume pane was not a gap. The pack draws it with its own ECharts instance,
since ECharts is a shared module. Two contract gaps were closed in the SDK:
- `PanelTheme.echarts()`: the core charts' derived ECharts theme. Without it a pack would copy
  `deriveEChartsTheme`, including the canvas font (#225), and drift.
- `PanelContext.bound(slot)`: whether an optional slot is bound, so the volume pane does not depend on
  whether data has arrived.

The rule is `packs-use-only-the-public-contract` in `.dependency-cruiser.cjs`. It covers a pack's
shipped code, not its tests. It was mutation-checked three ways: a workspace package, a relative path
into another package, and an unlisted npm module.

The one source the issue asked for is the checked-in `client/packs/<id>/pack.json`:
- the monolith's Maven build copies it to `classpath:packs/`;
- the shell inlines it and lazy-imports the module.

Each side is pinned EQUAL to that directory, by `ViewTypeConfigurationTest` and the app-shell
`packs.test.ts`, so the server and the shell cannot disagree.

The release tooling stamps, packs and checks `client/packs/*` beside `client/packages/*`.
`dev-harness.json` moved to metadataVersion 1.22 for the migrated panel. The `charts` vector's ohlc and
volume column cases were dropped, because their rules now live in the pack's slots.)*

**Docs updated in the same change:**
- doc 02 (MVP chart list);
- `features/charts.md` and `features/charts/candlestick.md` (which moves under the pack);
- `components/frontend/charts.md`;
- plan task 22;
- doc 07.

### D10. Loading at startup, same-origin, the CSP unchanged

**Serving.**
- The UI server serves `GET /packs/index.json`. For each **operator-installed** pack (D1) it gives:
  - the **full parsed declaration**;
  - the bundle path from the pack's `pack-index.json`.

  First-party packs are compiled in and are listed by id and version only *(S5 below; D1)*.
- It serves the files under `/packs/<id>/`:
  - with normalised paths that cannot leave the pack directory;
  - with `Content-Type: text/javascript` for modules;
  - with `X-Content-Type-Options: nosniff`.
- The shell reaches them same-origin:
  - in production through the reverse proxy (doc 11 gains the route);
  - in dev and e2e through a Vite `server.proxy` / `preview.proxy` entry for `/packs`, which does not
    exist today.
- `script-src 'self'` and its test are unchanged.

**Loading.** The loader lives **inside `AppShell`**, not in app entries, and runs on **every window
boot**: main, popped-out, and `#swpDialog`.
- **What waits.** Core panels mount immediately. So do first-party panels, once their lazy chunk
  resolves. Only **operator-pack-typed** panels, and the first-party version check, wait for the
  index. The loader fetches it with a timeout (default 5 s) and *(per S5 below: on a type's first mount, not at settle)* `import()`s each operator pack whose
  contract it implements. A window whose panels use no operator pack never waits on it.
- **What counts as a failed index.** A non-200 response, a timeout, or a response whose
  `Content-Type` is not JSON or that does not parse as the index shape. That last case covers a
  static host answering an unknown path with `index.html` and a 200.
- **What a failure does.** It leaves every operator-pack-typed panel in the problem state naming the
  cause, for example "pack index unavailable (check the /packs route)". The shell never hangs.
- A bundle can fail to import. Or its `definePack` can report an `id`, `version` or `contract` that
  differs from the index entry, which is version skew across a rolling deploy. Either way, that
  pack's types stay in the problem state until reload. Other packs and core panels are unaffected.
- There is no pack reload without a page reload. That is the boundary with ADR-0021 Phase 3.

**Shared modules.** A pack must use the shell's single React, react-dom, antd, ECharts and SDK
instances. There is no import map (facts).

- *(Superseded by S5 below: the registry, loaded lazily, is chosen.)* **Primary approach.** The shell's build emits each shared module as a stable-URL ES entry
  (`/sc-shared/<name>.js`) with **explicit named re-exports**, since React ships no ESM build. The
  shell's own code imports the same entries. The pack template's build preset rewrites bare imports
  to those URLs.
- **Fallback.** Before any `import()`, the shell fills a registry on `globalThis` with the module
  namespaces. The template's preset rewrites bare imports to a pack-local shim that reads the
  registry at evaluation time. This works because the registry exists before the pack's
  module-scope code runs, unlike anything passed in at mount.
- **The loader slice starts with a prototype**, and it must measure two things:
  1. one instance: a node a pack renders through `ctx.render` reads the shell's context and runs its
     hooks on the shell's React;
  2. the shell's bundle-size change, because shared antd and ECharts entries lose tree-shaking.

**The loaded path has an in-repo consumer and a browser test.** Under D1 every first-party pack is
compiled in, so nothing first-party exercises the following through `/packs`:
- the loader;
- shared modules;
- the proxy route;
- the content type, `nosniff` and CSP;
- the failure policy.

S5 therefore ships a **fixture operator pack**:
- **Where it lives:** `client/fixtures/packs/probe`, a **workspace package**. `client/fixtures/*` joins
  the workspace glob, so the probe builds against the **working-tree** SDK and loader, unlike the
  template, which builds against a release.
- **How it is built:** *(superseded by S5 below: `tools/e2e-monolith.sh` builds it, because the monolith starts first)* by the root `pnpm build`, which the e2e `webServer` already runs (#164), with
  the **one shared build preset** exported by `@soliscode/panel-sdk` (`@soliscode/panel-sdk/vite`).
  The template uses the same preset, so the probe exercises what third parties use.
- **How it is installed:** *(superseded by S5 below, including the SKIP_BUILD/CI trade)* `tools/e2e-monolith.sh` installs it into `webui.packs.dir` from that fresh
  build output, never from a stale `dist/`.
- **What it uses:** `ctx.render` with an antd component and a hook, plus an ECharts instance on
  `element`.
- **A second view type that throws on render.**
- **`"private": true`.** The probe is never published, because the ADR-0043 tooling publishes the
  workspace's non-private packages. `client/fixtures` joins the `pnpm arch` and knip scopes.

*(The spec and mutations below are superseded by S5's list, which adds the antd discriminator, the
held-index orderings and a third mutation.)* A Playwright spec in the dev-harness suite asserts:
- the probe renders through `/packs`;
- *(Sharpened by S5 below: the font family, which antd's default cannot produce.)* **one React instance**, through the portal: the pack's antd component carries the shell's
  `ConfigProvider` theme token, and a shell-provided context reads through `useContext` inside the
  pack's node;
- the problem state appears for a broken index (an HTML 200), a missing bundle, a contract mismatch,
  and a version mismatch;
- **containment**: with the throwing view open beside the probe's working view and a core panel,
  only the throwing panel shows the problem state, and the other two keep rendering.

**The mutation that proves it:** break the shared-module rewrite in the preset, so the probe bundles
its own React. The portal render then fails with an invalid-hook/dispatcher error, or the context
reads `undefined`, and the one-instance assertion goes red. A second mutation proves containment:
remove the per-portal boundary, the shell blanks, and the containment assertion goes red.

#### S5 as designed (#275), after the prototype

This section supersedes the D10 paragraphs it contradicts, which are marked. Design gate: two rounds
(round 1: four Majors, all addressed below; round 2: all clear, its Minors folded in).

**Prototype result: the registry approach (the "fallback" above) is chosen, loaded lazily.** Measured on
`demo` (all JS, gzipped; baseline 1,209 KB):

| Variant | Total | Main load |
|---|---|---|
| Baseline | 1,209 KB | unchanged |
| Eager registry (every shared namespace imported by the shell) | 1,549 KB (+28%) | +340 KB |
| …without the antd namespace | 1,362 KB | — |
| …without `echarts/charts` + `echarts/components` | 1,411 KB | — |
| **Lazy registry** (`import('./shared-modules.js')`) | 1,561 KB | **unchanged**; a separate 342 KB chunk |

The cost is the full antd and ECharts namespaces: a pack may use any export, so none can be
tree-shaken. Loaded lazily, Rollup keeps what the shell already uses in the shared chunk and puts the
rest in the registry chunk. That chunk is fetched **only when an operator pack's panel first
mounts**, so a deployment without operator packs (or a window that shows none) pays nothing. Within
one build each module has one instance, so the lazy registry hands out the shell's own React, antd and
ECharts. The browser spec proves this with a check a duplicate cannot pass (below).

The stable-URL entries (`/sc-shared/*`) are rejected. Every consuming app's build would have to
rewrite its own React/antd imports to those URLs, which puts the requirement on every application
rather than inside `AppShell`.

**The shared set (contract 1):**
- `react`, `react/jsx-runtime`, `react-dom`;
- `antd`;
- `echarts/core`, `echarts/charts`, `echarts/components`, `echarts/renderers`;
- `@soliscode/panel-sdk`.

**Registry:** `globalThis.__SC_SHARED_MODULES__`, a frozen map from module id to namespace, set by the
lazy chunk before any operator bundle is imported.

**The preset, `@soliscode/panel-sdk/vite`.**
- **Shipping.** A plain `vite.mjs` in the package: `exports["./vite"]`, listed in `files`, with `vite`
  as an optional peer dependency.
- **Shims.** It rewrites every shared id to a virtual shim. The shim reads the registry at evaluation
  time and re-exports `default` plus the named exports. A missing registry is a clear thrown error,
  which surfaces as a load problem.
- **Export names.** Computed at build time, by resolving the id through Vite from the pack's root and
  importing it in Node. A CJS module's `default` keys count too.
- **Fails the build on** any import of a shared package that is not in the set. That covers
  `react-dom/client` (a pack must not `createRoot`, D4), `react/jsx-dev-runtime`, `antd/es/…`,
  `antd/lib/…`, a bare `echarts`, and any other `echarts/…` path. Any of them would bundle a second
  copy unseen.
- **Output.** A lib-mode ES bundle named `<id>-[hash].js`. It inlines dynamic imports and fails the
  build on emitted CSS or assets, so the output is one flat bundle the server can serve.
- **Writes** `pack-index.json` (`{ "bundle": "<file>", "version": "<declaration version>" }`) and copies
  `pack.json` into the output.

**Server (monolith, the UI server):**
- **Reading the directory.** `webui.packs.dir` (blank means none) is read once at boot, in a `@Bean`
  (`OperatorPacks`), and merged with the classpath first-party declarations by
  `ViewTypeConfiguration`. Each non-dot subdirectory `<dir>/<id>/` holds `pack.json`.
- **Boot failures.** These fail the boot:
  - a configured path that is not a directory;
  - a pack subdirectory with no readable `pack.json`;
  - a declaration that does not parse;
  - a directory name that is not the declaration's id;
  - an id that equals a first-party one, or another operator pack's (naming both origins).
- **Reported, never a boot failure** (in the index entry's `problem`, with `bundle: null`):
  - a missing or unreadable `pack-index.json`;
  - a bundle name that is not one plain file in the directory;
  - a `version` that differs from the declaration's.
- **`PacksController` (all profiles):**
  - `GET /packs/index.json` returns
    `{ "firstParty": [{id, version}], "operator": [{ declaration, bundle, problem }] }`, served
    `no-cache` with `nosniff`. It is written with the module's Jackson 2 mapper: Boot 4's web layer
    would serialise the `JsonNode`s as beans.
  - `GET /packs/{id}/{file}` looks `{id}` up in the operator map. It is never resolved on the
    filesystem, so first-party and unknown ids 404. Then:
    - `{file}` must match `[A-Za-z0-9_][A-Za-z0-9._-]*`: one segment, no leading dot, no `/`, `\`
      or `..`;
    - the extension must be `.js`/`.mjs` (`text/javascript`) or `.json`/`.map`
      (`application/json`), else 404;
    - the file's REAL path must stay under the pack directory's real path, so a symlink cannot
      escape.

    Every response carries `nosniff`.
- **Server tests, each check with a mutation:**
  - `OperatorPacksTest` covers every boot failure and every reported problem above.
  - `PacksHttpIntegrationTest` uses real HTTP through Tomcat. It covers the index shape and headers,
    and the module type with `nosniff`. Every one of these is refused: a symlink escape, an encoded
    `..%2F`, an encoded `%2e%2e/`, a dot file, an unserved extension, a missing file, a first-party
    id, an unknown id.
  - Mutations: removing the real-path check turns the symlink case red; removing the name pattern
    turns the dot-file case red; removing the extension map turns the `.txt` case red.
- **The index shape is pinned by a shared fixture,** `metadata/vectors/packs/index.json`. The Java
  controller test asserts it emits that shape, and the TS index parser reads it.
- **Reachability.** In dev and e2e, the Vite dev and preview servers of **both** apps (`dev-harness`,
  `demo`) proxy `/packs` to the UI server, at `SC_E2E_SWP_PORT` or 8080. In production the reverse
  proxy routes it (doc 11). CSP is unchanged: `script-src 'self'`, and the `connect-src 'self'` that
  already exists.

**Client.** One pack registry per window: a module singleton that can GROW and that emits a change.

- **The loader.** It is started by the first `AppShell` mount (every window kind renders `AppShell`:
  main, popped-out, `#swpDialog`). It fetches `/packs/index.json` with a 5 s timeout.
  - The fetch is injectable. AppShell takes an optional `packIndex` prop: a URL, or `false` for none.
    The registry has a test-only `reset`, so component tests neither fetch nor leak the singleton.
  - **A failed index** is any of: a non-200 response; a timeout or network error; a non-JSON
    `Content-Type`; a body that does not parse to the index shape. It is logged once, and the registry
    settles as "index unavailable".
- **On success, declarations only.** No module is loaded at settle; operator bundles load on first
  mount, through the registry's existing per-pack `loads`.
  - **First-party skew.** Any of these puts the compiled-in pack's types into a problem naming both
    versions (or "not installed on the server"):
    - a listed first-party pack whose version differs;
    - a compiled-in pack the index does not list;
    - an operator entry whose id equals a compiled-in pack (an older server that lacks it).

    Under ADR-0015 N±1, each means the server validated against a different declaration, or none.
  - **Operator packs.** Each declaration is parsed with the shared parser, and its types are
    registered. An entry with a `problem` registers its types with that problem as their load
    result.
- **Loading an operator pack** (first mount of one of its types):
  1. await the lazy shared-module chunk;
  2. `import(/* @vite-ignore */ bundle)`;
  3. `checkModule` against the declaration: contract, id, version.

  A failed import is a problem.
- **What waits, and the mechanism.** A pack view shows a "Loading panel pack…" placeholder until its
  pack mounts (never a blank panel, D8): while its type is unknown, while its module loads, and before
  its first SUBSCRIBED. It waits for the registry to settle,
  then mounts or shows its problem. With the index unavailable, the problem says "pack index
  unavailable (check the /packs route)". Core and first-party panels never wait.
- **Already-mounted panels.** A mounted pack view subscribes to registry changes. When its type gains
  a problem (first-party skew arriving after mount), it unmounts the pack and renders the problem.
  This is the ONE switch path: a view mounting after settle reads the problem before mounting.
- **Settings registered late.** An operator pack's settings reach every settings service the window
  built, through a registry listener. The listener is installed in an EFFECT with cleanup, never in
  the `useState` initializer the service is built in: StrictMode runs that initializer twice, and the
  discarded copy's subscription would leak (the `connectExternalSync` hazard in
  `settings-service.ts`). On subscribe it re-applies the registry's current set, so growth between
  construction and the effect is not lost. `SettingsService.registerAll`
  gains the semantics `setMetadataDeclarations` already has:
  1. register;
  2. revalidate stored values (a stored value for a newly declared id that fails it is dropped);
  3. notify.

  A service built after settle gets the grown set at construction. The panel header and settings
  menu read applicability from the window's (grown) registry, not a static one, and `AppShell`
  re-renders on registry growth. Unit test: a stored invalid value for a late-registered id is
  discarded, and watchers fire.

**Probe and spec:**
- **Workspace.** `client/fixtures/packs/probe` is a private workspace package. `client/fixtures/**`
  joins the workspace glob, `pnpm arch` and knip.
- **Build.** It is built with the preset. It has two types:
  - `probe.widget` renders, through `ctx.render`, an antd `Button` and a node that reports
    `theme.useToken().token.fontFamily`, plus an ECharts instance on `element`;
  - `probe.boom` throws on render.
- **Install.** `tools/e2e-monolith.sh` installs it when the profiles are `dev` alone (the dev-harness
  suite; the demo suites get no packs directory). It builds the probe with Turbo before the JVM
  starts, into a fresh temporary `webui.packs.dir`.
  - Playwright starts its web servers one at a time, each awaited (`createPluginSetupTasks`), so this
    build never overlaps the preview's root build.
  - `SC_E2E_SKIP_BUILD` and CI skip it the way they skip the jar. The install then uses the probe's
    existing `dist`, and refuses to start if there is none. That is the same stated trade as the jar.
    When CI returns, the `integration:monolith` job needs the probe `dist` as an artifact beside the
    jar.
  - The monolith web server's timeout grows to cover the probe build.
- **Publishing.** The probe panels reach a document through a dev-only endpoint,
  `POST /dev/metadata/extend` with `{ panels: [...], menu: [...] }`. It publishes the baseline plus
  those panels at 1.22, through the normal validated path. A refusal is a 422 carrying the errors,
  not a 500. `/dev/metadata/reset` restores the baseline, and the spec calls it in a `finally`. The
  bundled `dev-harness.json` never names probe types, so a boot without the packs directory still
  validates.
- **The spec asserts (real `/packs` unless stated):**
  - **It renders through `/packs`.**
  - **One React AND one antd.** The `useToken` node reports the shell's `UI_FONT_FAMILY`, and the
    probe `Button`'s computed `font-family` equals a core antd control's. antd's default font stack
    differs, so a duplicated antd fails this, as does a duplicated React (invalid hook).
  - **Containment.** `probe.boom` beside `probe.widget` and a core table shows only its own problem.
  - **Deterministic orderings** (`page.route` HOLDS the index until released):
    - an operator panel shows "Loading panel pack…" while held, and mounts on release;
    - a mounted finance panel switches to the skew problem when a skewed index is released after it
      rendered;
    - a finance panel opened after a skewed index settles mounts straight into the problem.
  - **Problem states:**
    - the server's own reported problem: a second, distinct checked-in fixture pack
      (`client/fixtures/packs/probe-stale`, its own id and types) whose `pack-index.json` states a
      version its declaration does not, so the SERVER emits `bundle: null, problem`;
    - an HTML 200 index (`page.route`);
    - a 404 bundle (`page.route`);
    - a contract mismatch and a version mismatch, served by a test-only bundle variant via
      `page.route`.
- **Client unit tests** cover the index parser (on the shared fixture), the failure classes, skew,
  late registration, and the switch path. They do this with a fake fetch, independent of the browser.
- **The three named mutations:**
  - breaking the preset's shim makes the probe bundle its own React, and the one-instance assertion
    goes red;
  - un-sharing antd alone makes the font-family assertion go red;
  - removing the per-portal boundary blanks the shell, and the containment assertion goes red.

*(As built in #275, beyond the design above:*
- *The preset's guard applies to TRANSITIVE imports too. When the antd-unsharing mutation bundled
  antd, its own `react-dom/client` import failed the build, which is the guard working: a dependency
  that would ship a second copy is refused, not only the pack's own code. To run that mutation, the
  guard had to be loosened for that one import as well, and the font assertion then went red,
  reading antd's default stack.*
- *The monolith tests found two server defects:*
  - *path variables need explicit names (the module does not compile with `-parameters`);*
  - *Boot 4's web layer is Jackson 3, so the index is written with the module's Jackson 2 mapper.*
- *The lint gate needed per-line, reasoned exceptions:*
  - *the shell's one runtime `import()` of a bundle, which also refuses anything but a `/packs/`
    path itself;*
  - *the preset's build-time Node imports and `pack.json` reads.*
- *Where the build differs from the design above:*
  - *Test isolation is a `fetch` stub in app-shell's `vitest.setup.ts` (the index answers 404), not a
    registry `reset`.*
  - *`/dev/metadata/extend` takes `{ panels }` only. The catalog opens panels without a menu entry.
    The document stays at the baseline's metadataVersion (1.22 already), and the app version is
    derived from the panels' content, so different panel sets do not collide on one version.*
  - *The server-refused fixture is `client/fixtures/static-packs/stale` (no build).*
  - *The bundle URL is checked against the EXACT shape the server mints, in the index parser and again
    in the one runtime `import()`. A `/packs/` prefix alone would allow `/packs/../x.js`, which the
    browser normalises out of `/packs` (code review).*
  - *A shim warns once, naming them, when the shell's copy of a shared module lacks names the pack was
    built against. The contract-1 shared set has no version check of its own.*
- *Measured named mutations, all red:*
  - *preset React unshared: the probe bundled React and never rendered;*
  - *antd unshared: `useToken` read antd's default font;*
  - *no per-portal boundary: the shell blanked;*
  - *the switch path, the waiting, revalidate, notify;*
  - *each serving rule.)*

### D11. Template, kit, schema

- **`tools/pack-template/`** is a standalone project outside every workspace, building a one-panel
  pack against a **release** of `@soliscode/panel-sdk`. It has its own `verify.sh`, run after any
  SDK change (the #238 lesson).
  - **What it proves:** an out-of-repo pack **builds** against a released SDK and passes the **kit**.
  - **What it does not prove:** that a pack loads in a browser. That is the S5 probe's spec (D10). The
    two together are G3's proof.
- **`@soliscode/panel-sdk/testing`** is the kit. It checks that:
  - the pack never calls `createRoot` (React UI goes through `ctx.render`, D4). The kit's test
    environment spies on `react-dom/client.createRoot` while it mounts each declared view, so this
    covers only code paths that run during the kit's mount;
  - the declaration passes the `packs` fixture rules;
  - every declared type has a mount;
  - each mounts against a fake context and disposes cleanly;
  - `reportProblem` works (defence in depth, D8).
- **The application-definition JSON Schema** is **release-published** and covers the core types and
  the **first-party** packs. It is generated from the view-type catalog and the setting/option
  vocabulary. Operator-installed packs ship their own schema fragment, generated by the template's
  build. This release does not serve a per-deployment schema.

#### S6 as designed (#276)

This section refines D11; where it narrows a D11 or D8 sentence, it says so. Design gate: two rounds
(round 1: five Majors and six Minors; round 2, against the code: one Major, a false green in the gate,
and four Minors). The MR review's findings are folded in too. Each is addressed below, with its mutation
where it has one.

**Facts it rests on** (each established by reading the named line, not recalled):

- *What the shell refuses about a MODULE.* `packs.ts` `operatorLoad`: a bundle whose DEFAULT export is
  not a `{ views }` object ("does not export a pack (definePack) as its default"; first-party load also
  reads `m.default`). `checkModule`: a contract outside `SUPPORTED_CONTRACTS`, or an id or version that
  differs from the registered declaration. `registry.load` (`packs.ts:241`): a declared type with no
  entry in `views`. A mount the declaration does not name is ignored.
- *What the shell does with each pack failure.* `pack-view.ts`: a throwing `mount` is "failed to
  start"; a throwing `dispose` is "failed while stopping"; a render throw is caught by the per-portal
  boundary (D4 §Containment); a throwing DATA listener is "failed while updating" (`guard`).
- **The gate found a containment hole, closed in this slice.** Only DATA listeners were guarded. A
  pack's `theme.onChange`, `visibility.onChange`, `regionLabel.onChange` and `settings.watch` callbacks
  went straight to shell objects with no try/catch (`ThemeEngine.emit` loops its callbacks bare), so a
  throwing theme listener escaped into the theme switch and skipped every later subscriber, and a
  LEAKED one kept calling into a disposed pack. `context()` now routes every one of them through
  `heldListeners(guard)`: each runs under `guard` (a throw is this panel's problem), and all are dropped
  when the pack is, as the data feed's already were. Mutation: hand any ONE of the four callbacks over
  unwrapped and exactly that kind's two `pack-view.test.ts` cases go red (each run separately).
- *What the shell hands a pack.* `pack-view.ts` `context()`: `options` from `resolveOptions`; `bound`
  from the view's `bind` (always true for a required slot: the D8 pre-check refuses the view first, and
  `contract.ts` documents it); `theme.echarts()` from `deriveEChartsTheme(tokens)`; `render` and
  `reportProblem` live only until dispose, which the shell runs FIRST, then stops the feed and clears
  the portal.
- *createRoot is already unreachable in a BUILT pack.* The preset refuses every import of a shared
  package outside the shared set; `react-dom/client` and `react-dom/profiling` are outside it. The kit's
  check covers the pack's SOURCE as its tests run it.
- *The in-repo kit and an installed kit load differently.* In the workspace the SDK resolves through a
  symlink to a path with no `node_modules`, so vitest INLINES it; installed, it is under `node_modules`
  and EXTERNALIZED (Node loads it; no plugin sees its imports). The SDK's own tests therefore cannot
  speak for an author's install; the template's gate does (below).
- *jsdom has no layout, no paint, no 2D canvas, ResizeObserver or matchMedia.* ECharts' canvas renderer
  throws there (measured: `setOption` throws, the painter raises a window error), so a kit running a
  shipped ECharts pack in bare jsdom fails a correct pack.

**The kit, `@soliscode/panel-sdk/testing`.** Test-only: not a shared module (the preset refuses it in a
bundle), never imported by the shell.

- `checkPack(entry, declaration): Promise<PackReport>` and `assertPack(…)` (throws listing every
  failure). `entry` is the pack's entry MODULE (`await import('./index')`), checked exactly as
  `operatorLoad` checks a bundle: its default export. `declaration` is the raw `pack.json`, parsed with
  the shared rules (`parsePackDeclaration`, the `packs` fixture); its errors are failures.
- For each declared view type, a fake `PanelContext` built from the declaration, and **three cases**:
  1. every slot bound, sample values of each slot's first accepted column type;
  2. only the required slots bound (when the type has optional ones);
  3. every slot bound, every value ABSENT (rows without the fields; series that hold no points).

  Each case: mount → render → a data change → a theme change (light → dark built-in tokens, through
  `deriveEChartsTheme`) → hidden → a data change and shown → a region-label change → each declared
  setting changed to another valid value → dispose. After each step the kit flushes React (`act`),
  microtasks and one animation frame (two after dispose), so a paint deferred to a frame runs inside
  the check.
- **Narrowing D8:492 and D11:879, "missing slot is reported, not thrown".** There is no
  "required slot unbound" case: `bound()` is documented as always true for a required slot, so failing a
  pack that relies on it would demand dead code. Case 3 is the reachable form of a missing value, and
  requires *not thrown*; reporting is the pack's choice, recorded as a note.
- **Failures** (each is a refusal or a panel problem in the shell): a declaration that does not parse;
  no default-export pack; contract, id or version mismatch; a declared type with no mount; a mount the
  declaration does not name (*stricter than the shell*, which ignores it: it is almost always a misspelt
  type); `mount` not returning `{ dispose }` (*stricter*: the shell tolerates `undefined`; the type
  does not); a throw from mount, any listener (data, theme, visibility, region label, a settings
  watcher), or dispose; a React render error; an error event on `window` (a throw from a FRAME
  callback: jsdom's `requestAnimationFrame` reports it there); `createRoot` or `hydrateRoot` called by
  the pack, during a check or BEFORE it (a pack's module scope runs at import, before `checkPack`
  watches: such roots are held and reported by the next check); and a problem reported in case 1, where
  the data is valid.
- **Notes, not failures:** a problem reported in cases 2 and 3, and a subscription still held after
  dispose (the shell now drops those itself, above, so it is hygiene, not a user-visible problem).
  After dispose the fake clears the pack's portal, as `unmountPack` does, so a React pack's effect
  cleanups run whether or not its own dispose renders `null`.
- **`PackReport.ran`** lists each type × case and the steps that ran, so a caller can assert the kit
  did its work, not just that it returned (the gate does, below).
- **`reportProblem` works:** the fake records every call. `fakePanel(viewTypeOf(declaration, type))`
  is exported so a pack's own tests drive the same context and read what it reported and rendered.
- **One derivation, not two.** `resolveOptions` and the pack-setting → `SettingDeclaration`
  conversion moved from `app-shell` into the SDK; the shell and the fake both call them. Settings run
  through a real `SettingsService`; React renders through a portal into `element`, as `MountPortal` does.
  The fake's SERIES are its own and are defined here rather than shared: x in epoch millis for a
  timestamp x; one series per seriesKey value (`series-A`, `series-B`) when it is bound, else `''`;
  notification in a microtask after the change, as `seriesFeed` notifies; no `historyDepth` trimming
  (the fake holds a few points).
- **`panelPackTest()`** (from `@soliscode/panel-sdk/vite`, beside `panelPack()`) is the pack's vitest
  config, and must not include `panelPackPlugin` (that shims the shared modules to a registry only the
  shell installs). It carries:
  - the **createRoot spy**: every `react-dom/client` and `react-dom/profiling` import in the transformed
    graph becomes a module re-exporting the real one with `createRoot`/`hydrateRoot` reporting to a
    `globalThis` hook first; the kit ignores the root it makes itself;
  - the **guard**: the spy PLUGIN sets `SC_PANEL_KIT_GUARD=1` in its own `config()` hook, so a config
    that drops the plugin drops the flag too, and the kit then FAILS ("not running under
    panelPackTest()") instead of reporting a check it could not make;
  - **`test-setup.mjs`**, shipped by the SDK: ResizeObserver, matchMedia and a 2D-canvas stub, each only
    where the environment lacks it. The kit runs a DOM without layout or paint; what a panel LOOKS like
    is a browser test's job. Mutation: without the setup file, the finance pack's SHIPPED module (canvas
    renderer) fails the kit.
- **Limits, stated in the SDK:** a dependency vitest externalizes is not transformed, so a `createRoot`
  inside one is not seen (the build's refusal covers a built pack); work deferred past the flush is not
  seen; a throw from a TIMER callback, or an unhandled rejection, is a Node error under vitest's jsdom
  (its `setTimeout` is Node's), never a window error event, so the kit does not attribute it: vitest
  reports it and exits non-zero, and the gate fails on that exit code (below); and checks share global
  hooks, so two must not run at once (`it.concurrent`).

**The template, `tools/pack-template/`.** A one-panel pack (`example.list`: rows, a required `label`, an
optional numeric `value`, an option; rendered with an antd `Table` through `ctx.render`), its
`pack.json`, `vite.config.mjs` (`panelPack()`), `vitest.config.mjs` (`panelPackTest()`), a test running
`assertPack` and one driving `fakePanel`, and a README. Its `@soliscode/panel-sdk` is pinned to the
first release that ships the SDK (0.1.2), and stays there: it names where an author starts, and the
README says to set the release they build against. The gate never reads it (it overrides or rewrites it
per mode), so an old pin cannot make the gate test an old SDK. Its `react`, `react-dom` and
`antd` ranges must EQUAL the shell's (`app-shell` devDependencies), which the gate checks; a range
resolves to the newest in range, not the shell's lockfile, and the shared-module shim warns at runtime
if the shell's copy lacks a name the pack was built against.

**`tools/pack-template/verify.sh`.** It copies the template to a scratch directory OUTSIDE the repo (no
lockfile; `@soliscode/*` excluded from pnpm's release-age policy there), installs, and runs `tsc`, the
tests and the build. **Narrowing D11's "against a release":** three sources for `@soliscode/*`:

- *default (the working tree):* builds panel-sdk's workspace dependency closure and `pnpm pack`s each,
  as `release.sh` stages them, installing through `overrides`;
- `--tarballs <dir>`: a release's staged tarballs. `release.sh` runs
  `$DIR/src/tools/pack-template/verify.sh --tarballs "$DIR/npm"` (C's own script and template) in its D7
  checks, beside the plugin template;
- `--released 0.1.N --registry <url>`: a published release, no overrides. Rehearsed against a throwaway
  Verdaccio running the committed config.

It is a release gate (`gates.list`: `pack-template`) and is run after changing the SDK's MAIN sources
(the #238 rule). What it asserts:

- **freshness:** the SDK is installed under the scratch `node_modules`, not linked into the repo, and
  (tarball modes) its `dist/testing.js` is byte-identical to the tarball just packed;
- **the tests ran:** vitest's JSON report, the EXACT set of test names, all passed (an unexpected test
  fails too), AND each vitest run's exit code. Round 2 measured why both: an error thrown outside any
  test makes vitest exit 1 while its JSON report still says every test passed. Mutation: a template
  mount that throws from a `setTimeout` was GREEN on the report alone; it is red on the exit code;
- **the kit ran:** `PackReport.ran` for the template (carried in the test's `meta`) equals EXACTLY
  `example.list` × three cases × every step. Mutation: a kit loop that runs no case left the template's
  own "passes the kit" test GREEN; this check, and every selftest case, went red;
- **the kit is live in an installed copy:** `verify/kit-selftest.test.tsx` (copied in by the script
  only) has one deliberately broken pack per failure class (23 cases, including a declaration that does
  not parse, each listener kind throwing, and a root created before the check) and asserts each by name,
  plus the template passing with no failures and no notes; `verify/no-guard.*` runs the kit WITHOUT `panelPackTest()` and
  expects it to fail. Mutation: a spy plugin that redirects nothing turns exactly the createRoot and
  hydrateRoot cases red;
- **the build went through the preset:** one bundle plus `pack.json` and a `pack-index.json` naming it
  at `pack.json`'s version; the bundle reads `__SC_SHARED_MODULES__` and carries no React of its own.
  Mutation: `panelPack()` without its plugin fails all three.

**Found on the way: a release blocker from #275.** The release's npm consumer check imports every entry
point of every package; `panel-sdk/vite`'s types import `vite`, an optional peer the consumer never
installed, so the next release would have stopped there. `release_lib.py`'s consumer now installs every
package's optional peers (a consumer importing that entry has them), with a selftest case.

**What proves what, after S6.** The template proves an out-of-repo pack builds and passes the kit
against what a release ships; the S5 probe proves a pack loads; the finance pack's tests run the kit on
its shipped module in-repo. The operator-pack schema fragment D11 mentions is S7's.

#### S7 as designed (#277)

This section refines D11's third bullet; where it narrows it, it says so. Design gate: two rounds. Round 2
returned three Majors, each a small fix folded in below (a JSON Schema `if` pitfall, an unenforced
"constrains nothing", missing Turbo build inputs). Round 1 returned four Majors, all one species: a universal claim ("never stricter than the validator") resting on
examples (the corpus) where it needed an enumeration or an impossibility. The design below replaces it
with an impossibility for the hand-written part and an enumeration for the rest.

**Facts it rests on** (each established by reading or running, not recalled):

- *The validator reads raw JSON (`JsonNode`, no bound model), so it ignores most unknown keys, coerces
  some values and treats `null` as absent in many places.* For example:
  - `actions[].label` is never read by publish;
  - `menuOrder` and `menuGroup` accept `null` (`ActionMenus.java:135-142`);
  - `hidden` and `searchable` are read with `asBoolean(false)`, so `"true"` publishes;
  - gauge `min`/`max` are read with `asDouble`.

  A schema typing these from what documents usually contain would underline documents that publish.
- *Where publish DOES close a key set*, and what S7 does with each:

  | closure | S7 |
  |---|---|
  | a pack view's `bind` keys = its slots; values non-empty strings; required slots present (`ViewBindings.java:74-107`) | **closed** |
  | a pack view's `config` keys = its options; values by `SettingValues.matches` (`ViewBindings.java:115-128`) | **closed** |
  | a view's `settingDefaults` keys = the settings its type consumes (`ViewBindings.java:131-159`) | **closed** (keys; values only for a pack's own settings, whose declaration the schema can see) |
  | `bind` on a core view type refused (`ViewBindings.java:59-60`) | **closed** |
  | a form view's command, `config.command` or top-level, non-empty (`MetadataValidator.validateViewContent`, un-gated, added by #287 after S7) | **key presence only** (one of the two keys), since a present-but-blank one is publish's to refuse |
  | `settings[].default` by `SettingValues.matches`, for its `COVERED_TYPES` only, null/absent skipped (`SettingValues.java:83-96`, un-gated) | **type only, and not for `enum`**: the bounds and enum members are SIBLINGS of `default`, and JSON Schema cannot compare against a sibling. Typing an enum default (say as a string) would refuse `values: [1, 2]` with `default: 1`, so it stays open |
  | `format` object keys (`ColumnFormats.java:449-454`), `format.intl` keys (`:285-315`) | open: closing them would hold (publish refuses `format` below 1.13), but the key sets are a third copy of locale-dependent lists; publish names a bad one |
  | a paramMap value is `ref` or `literal` (`ParamMap.java:139-142`) | open: always safe; not worth a copy |
  | pipeline stage members (`VirtualStages.java:53-61`) | open: gated at 1.17 |
  | toolbar container keys (`ActionControls.java:871-879`) | open: versioned placement vocabulary |
  | command-target `bind` keys = the command's params (`MetadataValidator.java:1583`); `linking` `fields` keys = columns (`LinkRules.java`) | open: cross-references the schema cannot resolve |

- *Every closure S7 makes holds at EVERY metadataVersion the schema admits.* Below 1.22, publish
  refuses `bind`, `settingDefaults` and pack view types outright (`ViewBindings.checkView`, the `!v122`
  branch), so a schema that closes them can never be stricter there. The `settings[].default` check is
  un-gated. That is the rule for the future too: close only what publish closes at every admitted
  version.
- *The corpus.* 145 documents in the repo that the server accepts:
  - every vector case with `server.valid: true` in actions-framework, charts, dialogs, link-events,
    packs, panels, pins and view-params;
  - the three bundled documents.

  `packs/views.json` cases install their own pack (`case.packs`), so their schema is built per case.
  Three more documents live in the consumer projects.
- *Vocabularies with no single runtime source in TS:* the four core view types (Java `VIEW_TYPES`
  only), the app setting types (a non-exported `SETTING_TYPES` in `interpreter.ts`), and chart types
  (a private set in `interpreter.ts`). The core types' consumed settings ARE a shared fixture
  (`metadata/vectors/view-types/consumed-settings.json`), and its keys are the four core types.

**The rule: the schema constrains only what publish closes at every version; everything else is
description.**

- **The hand-written part constrains NOTHING: never stricter by construction.** Every section and the
  objects under it list their known properties, each with a `description` (hover and completion) and,
  where a value set is known, `examples` (completion, never validation). It has no `type`, `enum`,
  `required`, `const` or closed object.
- **The generated part closes exactly the "closed" rows above.** Each is derived from the same
  declaration publish reads:
  - pack views from `pack.json` through `parsePackDeclaration`;
  - core types' `settingDefaults` keys from `consumed-settings.json`;
  - a form view's command key (#287), a fixed rule with no declaration;
  - `settings[].default` by type for `COVERED_TYPES` except `enum`, allowing `null`.

  Single-subschema closures use `additionalProperties: false`, which every draft and editor supports.
  **Every conditional REQUIRES the key it tests.** In JSON Schema, `if: {properties: {type: {const:
  "integer"}}}` is TRUE when `type` is absent, so a setting with no type and a string default would get
  every type's `then` applied and be rejected. Publish accepts it, because `checkDefault` reads type `""`,
  which it skips. Round 2 measured this with ajv. Every `if` is `{required: [k], properties: {k:
  {const}}}`. Mutation: drop the `required`, and the "a setting with NO type keeps any default" test goes
  red.
- **Value rules, as `valueMatchesDeclaration` decides them (pack options and pack settings):**
  - `boolean` and `string`/`color` become their JSON type;
  - `integer` becomes `integer`, and `number`/`duration` become `number`, each with `minimum`/`maximum`
    only when the bound is a finite number;
  - `enum` becomes `enum` of its SCALAR values (null included: publish matches a null member), or `false`
    when there are none (ajv also refuses an empty `enum`);
  - `decimal` becomes a number with its bounds, or ANY string. **Looser, stated:** JSON Schema cannot
    parse a string as JavaScript does or bound its value.
  - **`integer` becomes `number` (with its bounds). Looser, stated (MR review):** publish accepts `5.0`
    for an integer, and a shared vector pins it. But VS Code's JSON service, the editor the docs name,
    decides `integer` from the literal TEXT (no `.`), so `"type": "integer"` would underline it. The
    runner could not see this, because `JSON.parse` turns `5.0` into `5` before ajv runs. So a test
    guards what the rules SAY: no generated rule contains `integer`. `multipleOf: 1` is no answer,
    because ajv checks it with `parseInt`, which refuses values from 1e21.
- **Completion lists that are hand-kept are labelled hand-kept, and cannot reject anything:**
  - core view types come from `consumed-settings.json`'s keys;
  - chart types and app setting types are short literal lists in the generator;
  - column types are panel-sdk's `COLUMN_TYPES`.

  A stale list costs a missing suggestion, never a false error.
- `metadataVersion` is described with `examples`, not checked. The schema is not version-aware.

- **Where the view rules apply (MR review):** only where publish validates a view: a panel's `view`,
  and a layout node's `view` when its `children` is not an array (`MetadataValidator.validateLayout`).
  A split node's stray `view` is never validated. The first build attached the rules to `$defs.view`,
  which every `layoutNode.view` `$ref`s, so it underlined documents publish accepts. The allow-list
  test could not see this: it checks the described nodes, not where a `$ref` carries composed rules.
  The rules now live in `$defs.viewRules`, applied at those two positions, and `$defs.view` stays
  description-only. Three split-node probes must validate; reattaching the rules turns all three red.

**The artifact.**
- **The package:** `@soliscode/app-schema` (`client/packages/app-schema`), published with every release
  by the existing npm path.
- **The schema:** `app-definition.schema.json` (2020-12), built at `pnpm build` and never committed. It
  covers core plus the FIRST-PARTY packs, read at build time from the glob the server's classpath copy
  uses (`client/packs/*/pack.json`), so the two sets cannot differ. A test pins that the schema's pack
  ids equal that glob's directories. No dependency on any pack package.
- **The generator:** `appDefinitionSchema({ packs })`, taking raw declarations.
- **The CLI:** `soliscode-app-schema [--pack <dir>]… --out <file>`, where `<dir>` holds a `pack.json`
  (a pack's root or its `dist/`). It composes first-party plus the given packs. It refuses, exiting
  non-zero and naming each problem, what the server's boot refuses about declarations: one that does
  not parse, two packs sharing an id, an operator pack reusing a first-party id. Unlike the boot, it
  does not require the directory to be named by the id, so that it can take a `dist/`.
  - **It runs where no React is installed (MR review).** The declaration parser imported
    `@soliscode/settings` for the value rule, and that package's main entry exports the settings UI,
    so loading the CLI loaded antd and React. The rule now has a React-free entry,
    `@soliscode/settings/values`, which panel-sdk imports. `verify.sh` runs the INSTALLED CLI with
    `react`, `react-dom` and `antd` made unresolvable.
- **Narrowing D11:** an operator pack's "schema fragment" is its `pack.json`. A second generated file
  would be one more copy to drift from the declaration publish reads.
- **"Never stricter" is scoped:** it holds for a deployment whose packs are exactly the ones the schema
  was built with.

**How it is proved:**

- **The corpus (no false errors):** all 145 accepted documents validate, each against the schema
  built for its case's packs. The test reads the vector files, so a vector added later joins the
  corpus.
- **The described part constrains nothing, enforced structurally:** a test walks it before the
  generated part is composed in, and allows only `description`, `examples`, `properties`, `items`,
  `additionalProperties` (a describing schema, never `false`), `$ref` and `$comment`. The impossibility is
  then a checked property, not a convention. Mutation: give `actions[].label` a `type`, and it goes red.
- **Described:** every key path in the corpus is described by the schema, or lies under a node marked
  `$comment: "opaque: <why>"` (a plugin's own `config`, say). A key of an author-keyed map (`params.<id>`,
  `chrome.<container>`, `dialogs.<dialog id>`, …) counts as described through the map's describing
  `additionalProperties`. A field added to documents and not to the schema fails this, rather than just
  going uncompleted. As built it found two description errors: `dialogs` is keyed by `dialog.<id>`
  directly, and `editable` is sometimes a list.
- **The closures catch what they claim:** a listed set of `packs/views.json` rejected cases (by name),
  each rejected by the schema AT the server's error path (`instancePath`). Every rejected case not on
  the list is unclaimed.
- **Value rules agree with the server:** a third runner over `metadata/vectors/setting-values`. For every
  case, the generated rule accepts every value the server accepts. A value the server rejects and the
  schema accepts must be on a stated looseness (`decimal` strings; non-integral finite numbers for
  `integer`, below).
- **`$schema` is accepted:** a new `panels` vector case with a top-level `"$schema"`, valid on both
  sides.
- **The shipped CLI runs from an install:** `tools/pack-template` gains `@soliscode/app-schema` and a
  `schema` script.
  - `verify.sh` packs app-schema's workspace closure beside panel-sdk's, and `--released` rewrites every
    `@soliscode` dev dependency to the release. A release older than app-schema's first cannot install
    it, and the install fails, naming it.
  - It runs the INSTALLED CLI on the built pack. It asserts that the template's view type is in the
    output with its `bind` closed and `label` required, beside the first-party types.
- **Mutations, each run and red:**
  - a `type` on a hand-written property: the keyword allow-list test fails;
  - a pack view's `bind` opened: two closure cases fail;
  - the integer bounds dropped: five value-runner cases fail;
  - the `searchable` description deleted: the described test fails;
  - `required` dropped from the generated `if`: the typeless-setting case fails.
- **Outside the repo, checked once:** market's prod and dev documents and simulator's document all
  validate against the built schema.
- **Turbo:**
  - the bundled documents join the test inputs (the #274 lesson);
  - the build reads `client/packs/*/pack.json` and `consumed-settings.json` from outside the package,
    so `app-schema/turbo.json` makes both BUILD inputs. Without that, a changed `pack.json` would leave
    a cached schema disagreeing with the server's classpath copy.

**Docs.**
- doc 07:
  - the schema is published, **advisory**, never stricter than publish, and not version-aware;
  - publish remains the authority;
  - its path is the package's.
- doc 12 lists the package.
- `docs/consuming` drops the gap and shows `"$schema"`, an editor mapping and the CLI.

**Not in this slice:**
- serving the schema from the UI server (D11);
- a version-aware schema;
- closing the "open" rows.

### Slices

Each slice must be **shippable alone and leave nothing worse** (CLAUDE.md §Slices). Order matters
where stated.

| Slice | Content | Shippable alone because |
|---|---|---|
| **S1** Setting values | the `setting-values` fixture; the Java value checker; `settings[].default` checked at publish, and the client's mirroring drop of a failing default (un-gated tightening). The `view-types` fixture moved to the slices whose code reads it (S2: core slots; S3: consumed settings), so it never ships with no consumer (#271) | it only adds a check that a broken default always deserved; every known document passes |
| **S2** Chart column gate | the core chart types' accepted column types, pinned by new `metadata/vectors/charts` cases (the `view-types` fixture moved to S3, where the client's D8 check is its second reader, #272); `ValidationInputs` with the virtual-schema plumbing; the `virtualSchemas` vector field; T9 and the virtual-table chart checks | it refuses nothing any known document uses (checked: bundled and consumer documents, D6) |
| **S3** Packs in-tree, metadata 1.22 | `panel-sdk` (public contract + internal `CoreContext`); the registry; the **new** compiled-in, lazy first-party registration seam (D1); the server's view-type catalog bean (classpath only: reading `webui.packs.dir` moved to S5, since an operator pack the server accepts before the loader exists would publish clean and render nothing) and its constructor injection; the `view-types` consumed-settings fixture; `bind`/`config`/`settingDefaults` validation **with** S1's value checks; the **client interpreter** for 1.22 and the cascade's default layer; D8's problem state; the per-portal error boundaries (D4 §Containment); a test pack (in the client and server TESTS only, never shipped); the withdrawal of `custom`/`editor` with the fixture migration to `table` (D2) | 1.22 opens only with the slice that renders it, so nothing publishes clean and renders nothing (#148) |
| **S4** Finance pack | `client/packs/finance` on the SDK only; candlestick removed from core; doc updates; the vector flip. `client/packs/*` joins the pnpm workspace glob, the `pnpm arch` paths, knip and Turbo, without which the depcruise rule checks nothing. The rule's mutation is a private import from the pack into `@soliscode/components`, which must turn `pnpm arch` red. `@soliscode/pack-finance` is **published**, as a dependency of the published `app-shell` | needs S3; the pack renders compiled-in |
| **S5** Startup loader | the shared-module prototype first; reading `webui.packs.dir` into the server's catalog; `/packs` serving + index (including first-party versions); dev/preview proxy; the loader in `AppShell` for every window boot; failure policy; the shared build preset; the **probe** workspace fixture pack and its Playwright spec (D10) | needs S3; it ships with its own in-repo consumer and browser test, and until it lands packs are compiled-in (S3), which is complete for first-party use |
| **S6** Template and kit | `tools/pack-template`, `verify.sh`, `panel-sdk/testing` | needs S5 (an out-of-tree pack is only loadable through it) |
| **S7** JSON Schema | generation and release publication | needs S3's catalog |

New core view types (KPI tile, Markdown panel) need S3. The release doc lists the other release
work, such as forms and publishing.

## Alternatives considered

- **Runtime loading from a URL in metadata (ADR-0021 P2 as written).** Rejected for this release:
  it is hot code deploy, gated on OQ11. Startup loading of operator-installed packs keeps the trust
  model server plugins already have.
- **A React-component contract.** Rejected. Shared React means a React major is a contract major
  either way (D4), so independence is not the reason. The reasons are these: the existing views are
  imperative mounts, a mount function versions only its argument, and a React contract would also
  version props and reconciliation semantics.
- **Packs talk to `ConnectionClient` directly.** Rejected. The pack would have to reimplement
  linking, backfill, fan-out and re-snapshot. The shell owning the feed is what makes the mapping
  metadata.
- **Core views use only the public `PanelContext`.** Rejected. It would make editing, portals, the
  command tracker and toolbar hosting contract-1 API, which is far more surface than any pack needs.
  The public contract is proven by the finance pack and the new core types instead.
- **Move the core types to `bind` now.** Rejected for this release. It migrates every document and
  the client parser for no capability, and D6 gives core types the same checks. It can be revisited
  at a metadata major.
- **A JSON Schema per pack for `config`.** Rejected. It needs a schema engine and a parser of
  operator-supplied schemas at boot. The typed option vocabulary covers what is needed, and a JSON
  Schema is generated from it.
- **Validate pack views in `MetadataService`, where virtual schemas exist.** Rejected as a second
  gate (D6).
- **Keep candlestick in core as well.** Rejected. Two implementations drift, and the move is the
  proof (G4).
- **Allow `params` on pack views now.** Deferred (D5). Linking already re-scopes series views, and
  params on a history buffer need their own design.

## Consequences

- **Positive.**
  - Every panel is declared, mapped, configured and defaulted in metadata, and refused at publish
    when it cannot work.
  - Each rule that exists in both languages is pinned by one fixture.
  - T9, the virtual-table skip, and the unchecked setting `default` are closed.
- **Negative.**
  - `PanelContext`, the shared-module set and its majors become public API.
  - A new boot-time failure: a bundled application naming an uninstalled pack.
  - Breaking metadata changes inside major 1 (withdrawals, candlestick), under a stated pre-1.0
    exception.
  - Shared antd and ECharts entries may grow the shell bundle (measured in S5).
- **Obligations.**
  - Slices S1–S7, filed under #270.
  - Docs updated in the slices that change them: doc 07, doc 11 (`/packs` route), doc 02,
    `dynamic-loading.md` P2, `components/frontend/app-shell.md`, `components/frontend/layout-manager.md`,
    and the chart docs.
