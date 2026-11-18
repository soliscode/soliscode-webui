# Demo-System Application (OSHI)

A second bundled demo application, **`demo-system`**, that exposes live information about the
machine the Java server runs on via the [OSHI](https://github.com/oshi/oshi) library (MIT; see
[ADR-0024](../decisions/adr-0024-oshi-demo-system-source.md)). Its purpose is to drive further
framework development with a concrete, non-financial feature set: several table-based panels
(processes, disks, network interfaces), streaming graphs of machine performance (CPU, memory),
and pie charts of current-value distributions — each slice creating real demand on a framework
surface (tables today; time-series chart bindings and the Phase-2 chart catalog later). The
Market demo (`client/apps/demo` + the monolith's bundled `demo.json`; the
[examples-tools-deploy](examples-tools-deploy.md) `examples/market-app` card describes a
planned tree that does not exist yet) remains the reference app; demo-system is the
development driver.

**Slice 1 (this design's build scope): one panel — the running processes in a table.**

## Dependency isolation

OSHI (and its JNA native-code transitives) is a demo dependency, not a framework one:

- A new Maven module **`server/webui-datasource-system`** is the **only** module that declares
  `com.github.oshi:oshi-core`. The version is pinned in the **parent POM** properties +
  `dependencyManagement` (like `postgresql.version`), NOT in `webui-bom` — the BOM's surface
  is SPI-exposed third-party versions only. Per the plugin layering rule
  ([modules/README](README.md) §Layering), the module depends on `webui-datasource-spi` (plus
  `webui-datasource-tck` at test scope, ADR-0037) +
  `webui-common` only; its external surface is the SPI plus OSHI. The name deliberately
  follows `webui-datasource-simulator` (compiled-in-capable source modules) rather than
  `webui-plugin-*` (external-integration plugins).
- **Mechanical guard**: a maven-enforcer `bannedDependencies` rule in the parent POM bans
  `com.github.oshi:*` and `net.java.dev.jna:*` repo-wide **in every scope but `test`** (test scope
  is exempt since #129 — Testcontainers pulls JNA at every version, and a test dependency is not
  in the product; ADR-0024 §2), in **its own enforcer execution**
  (`ban-native-deps`) — separate from `webui-enforcer` and soliscode-parent's `soliscode-enforcer` — so the two exempt
  modules (`webui-datasource-system`; `webui-monolith-app`, which hits the ban only
  *transitively* via its dependency on the module) override just that execution with
  `skip=true` and keep `dependencyConvergence` + the other base rules intact. The isolation
  is enforced, not aspirational.
- `webui-monolith-app` adds a compile dependency on `webui-datasource-system` and preloads
  the plugin class in its registry beside the market simulator. **Recorded consequence**
  (ADR-0024): the `webui-monolith` image — used for dev, CI, *and small deployments*
  (ADR-0002) — now carries OSHI + JNA. The production two-tier assemblies
  (`webui-server-app`, `webui-adapter-app`) remain OSHI-free; that is the hard isolation
  boundary. A monolith deployment that objects removes the one dependency, or runs the source
  out-of-process from the shaded `-plugin` jar (below) via `webui.plugins.dir`.
- **No OSHI executes outside `demo-system` — as an enforced invariant, not an assumption.**
  The preloaded registry instantiates the plugin class at startup under every profile
  (`MarketDataBackend` calls `new …Plugin().descriptor()`), and `DiscoveredPlugin` requires a
  public no-arg constructor and re-instantiates per source/restart. Therefore:
  `SystemInfoPlugin`'s constructor, static initializers, and `descriptor()` must not
  reference any OSHI type; the OSHI-backed sampler is created lazily when the host starts the
  source (first `init()`/subscription open), which the `MetadataSourceReconciler` does only
  when the active definition declares a `soliscode.system` dataSource. A unit test pins the
  invariant by loading `SystemInfoPlugin` through a filtering `ClassLoader` that refuses
  `com.github.oshi.*`/`com.sun.jna.*` and asserting construction + `descriptor()` succeed
  (OSHI is necessarily on the module's test classpath — the real-sampler smoke test needs
  it — so exclusion is per-load, not per-execution).
- **Java 25 native access**: JNA triggers restricted-native-access warnings (errors in a
  future release). The documented `demo-system` launch —
  `java --enable-native-access=ALL-UNNAMED -jar … --spring.profiles.active=dev,demo-system` —
  and the system e2e `webServer` command carry the flag; the `dev`/`demo` launches don't need
  it (no OSHI executes there, per the invariant above).

## Server: `webui-datasource-system`

- **Purpose**: a `DataSourcePlugin` (`soliscode.system`, SUBSCRIBE capability, ADR-0009)
  publishing host-system tables sampled from OSHI on the host scheduler.
- **Plugin-module contract** (doc 12 §plugins — followed in full, slice 1): `META-INF/services`
  registration, descriptor with JSON config schema, `solis.spi.version` POM property
  cross-checked against the descriptor, the datasource-SPI **TCK** subclass, the shaded
  `-plugin` classifier jar (shade-excluding spi/common), and the packaging IT — all mirroring
  `webui-datasource-simulator`.
- **Key contents**:
  - `SystemInfoPlugin` — descriptor, config, subscription lifecycle mirroring
    `MarketSimulatorPlugin`: on subscribe, seed full rows via `onRecord`; per sample, emit
    `onPatch` for changed fields of live pids, `onRecord` for new pids, deletes for exited
    pids. All emission runs via the host `Scheduler` so a misbehaving listener is contained.
  - `ProcessSampler` seam — **no OSHI type crosses it**:

    ```java
    interface ProcessSampler { List<ProcessSample> sample(); }
    record ProcessSample(long pid, String name, String user, String state,
        long kernelTimeMs, long userTimeMs, long upTimeMs,   // cumulative, per process
        long rssBytes, long threadCount, long startTimeMs) {}
    ```

    The plugin computes `cpuPercent = (ΔkernelTimeMs + ΔuserTimeMs) / ΔupTimeMs × 100`
    between consecutive samples of the same process, emitting `0` when `ΔupTimeMs ≤ 0`
    (same-millisecond or non-monotonic samples — never NaN/Infinity into the column); the
    OSHI implementation just copies `OSProcess` counters into `ProcessSample`. Delta computation, CPU%, pid churn, and
    exited-pid deletes are all plugin logic, unit-tested against deterministic fake samplers.
    The mandatory public no-arg constructor is production; a package-private constructor
    injects fakes.
  - **Pid reuse**: a process's identity is `(pid, startTimeMs)`. A known pid with a changed
    `startTimeMs` is an exited process plus a new one: emit delete + fresh full row and reset
    the prior-sample counters. The table key stays `pid` (single-column, per `RecordKey`).
  - Config: `sampleIntervalMs` (default `2000`), `processLimit` (default `0` = all; when set,
    **top-N by `cpuPercent`** computed over the full sweep, with explicit deletes for rows
    that fall out of the cap — membership churn is inherent and bounded by N). The cap
    **engages from the second sweep**: first-sweep `cpuPercent` is uniformly `0` (no prior
    sample), so the first sweep seeds uncapped and the second applies the cap with deletes.
  - **Overrun guard**: each sweep is timed; a sweep exceeding `sampleIntervalMs` logs and
    flips health to `DEGRADED` (recovering on the next in-budget sweep). The host scheduler's
    fixed-rate contract already prevents overlapping runs.
- **Slice-1 table** — `processes`, keyed by `pid`:

  | Column | Type | Source (via `ProcessSample`) |
  |---|---|---|
  | `pid` | int64 | `pid` |
  | `name` | string | `name` |
  | `user` | string | `user` (may be empty without privileges) |
  | `state` | string | `state` |
  | `cpuPercent` | float64 | computed between samples (above); `0` on first sight; may exceed 100 on multi-core hosts (matches `top`) |
  | `rssBytes` | int64 | `rssBytes` |
  | `threadCount` | int64 | `threadCount` |
  | `startTime` | timestamp | `startTimeMs × 1000` — the metadata `timestamp` type's carrier is int64 **microseconds** (the `FieldMap` convention; OSHI reports ms) |

- **Detail columns** (#180 slice 3), for the `record` view that shows ONE process — the list view
  does not render them:

  | Column | Type | Source (via `ProcessSample`) |
  |---|---|---|
  | `parentPid` | int64 | `parentPid` |
  | `priority` | int64 | `priority` |
  | `virtualBytes` | int64 | `virtualBytes` |
  | `openFiles` | int64 | `openFiles` — `-1` where the platform does not report it (OSHI's convention: a zero would be a measurement) |
  | `commandLine` | string | `commandLine` — **empty unless opted in**, see exposure |
  | `path` | string | `path` — likewise |
  | `workingDirectory` | string | `workingDirectory` — likewise |

  They ride the **same table and the same sweep**, not a second one, and cost no extra syscalls:
  OSHI populates all seven on the `OSProcess` objects returned by the single `getProcesses` batch
  the sweep already makes.

  On the wire, split by which kind of column it is — the claim is narrower than "one seed and nothing
  after", which is true only of the identifying three:

  - `commandLine`, `path`, `workingDirectory` and `parentPid` never change for the life of a pid, so
    they cost **one seed** and appear in no patch afterwards;
  - `openFiles` and `virtualBytes` move constantly, so they **do** patch — including for list
    subscribers that render neither. The marginal cost is small rather than absent, and it is worth
    stating why: `cpuPercent` changes almost every sweep, so nearly every live process is already
    sending a patch, and these add two int64 fields to a message that exists rather than a message
    that does not. A second table would instead stream every process again to serve a panel that
    shows one.

  Pinned by `detailColumnsSeedOnceAndPatchONLYWhenTheyMove`, which asserts the static columns are
  ABSENT from the patch rather than present-and-equal — so the cheap half cannot quietly become the
  expensive one.
- **Testing**: TCK subclass + unit tests driving `SystemInfoPlugin` through the SPI against
  fake samplers (deterministic pid churn, CPU tick sequences, cap eviction, pid reuse); one
  opt-in smoke test exercises the real OSHI sampler (`assumeTrue` non-empty; a skipped test
  contributes nothing to JaCoCo, so the ≥ 0.80 line gate is carried entirely by the
  fake-sampler tests); the packaging IT. **Build gates verified as part of the slice**:
  `mvn -P license-check verify` (expect an allowlist addition for JNA's
  `LGPL-2.1-or-later` spelling — JNA is dual-licensed LGPL-2.1/Apache-2.0, both
  OSI-approved) and `dependencyConvergence` (OSHI brings `slf4j-api`; pin if it diverges
  from the Boot-managed version).

## Exposure (doc 09)

The `processes` table publishes host process names, owning users, and lifetimes to any
entitled session — host introspection, not business data. Posture:

- **The operative gate is the DOCUMENT** (#203): `ResourceAuthorizer` indexes the active
  definition on every activation, so each table's `requiredRoles` gates SUBSCRIBE — and so do
  the `requiredRoles` of every table a virtual table's pipeline reads, transitively and at BOTH
  kinds (the physical sources and the intermediate virtual tables), since a derived table with
  no gate of its own would otherwise launder a gated source and a requirement on an
  intermediate would gate nothing. The same composite guards the `ACTION_PARAMS_GET`
  `table_ref`, which is client-supplied and reaches a servicer that reads rows under it.
  `threads` carries `system.read` as of #203; it previously had none, which was invisible only
  while the declaration gated nothing.

  This paragraph used to say the operative gate was `webui.rbac.tables.<table>` configuration
  and that the metadata field was "validated but not yet read at subscribe time". That was
  true, and it was the defect: nothing outside tests set the property, so the declaration
  gated **nothing at all** — not subscription, and not visibility either, because
  `MetadataFilter` applies its role test to the app, panels, commands and actions and never to
  a table. The config property survives **deprecated** and can only ever ADD a requirement,
  never cancel the document's, so a deployment that set it is not loosened on upgrade.

  The fail-closed hazard the old guidance correctly named — dev accept-all principals carry an
  empty role set — is answered by **`webui.oidc.dev-roles`**, which this profile sets to
  `system.read`. It cannot reach production: DEV mode requires both `webui.oidc.dev-mode=true`
  and the `dev` profile, and is refused under `prod`.
- The app is **demo/dev-only**: `demo-system` is documented and tested only alongside `dev`.
  Running the source in a production assembly is a deliberate operator act (drop the plugin
  jar into `webui.plugins.dir` on an adapter) and inherits the standard doc-09 entitlement
  path; the design endorses no production use.
- The column set is minimized **by default**, and the three identifying columns are **opt-in**
  (#180 slice 3). `commandLine`, `path` and `workingDirectory` are published EMPTY unless the data
  source's config sets `includeProcessCommandLines: true`; no environment is published at all.

  The original posture excluded them outright. What changed is that a detail panel exists to show
  what a process IS, and on a developer's own machine the command line is most of that answer. What
  did **not** change is the risk that motivated the exclusion, so it decides the default rather than
  the feature: `processes` publishes to any entitled session, and a command line routinely carries
  secrets — a token or password passed as a flag is visible in argv to anything that can read the
  process list. `demo-system.json` opts in, because it is a demo of the framework against the
  machine it runs on; a plugin dropped into a production adapter does not, unless an operator says so.

  Suppression happens **twice, on purpose, at two different altitudes**:

  - the **sampler is not asked to read them** (`SystemSampler.processes(includeIdentifying)`). Reading
    argv and blanking it afterwards would still have materialised a secret on the heap, where a later
    log line, audit record or heap dump could reach it. A value that was never read cannot leak;
  - the **plugin blanks them again** on the way in (`redact()`), at the one boundary every sample
    passes through — including the kill command's identity lookup. A sampler is a seam, and a seam is
    not a guarantee: the seed builder and the patch differ do not know the rule and must not, because
    a redaction applied at each writer is one the next writer forgets.

  Blanked rather than omitted, so the served schema keeps matching the published metadata. All of it
  is pinned, and the tests that matter assert the DEFAULT — the half a feature's own tests never
  cover: `identifyingColumnsAreEMPTYUnlessTheDeploymentOptsIn` (the seed),
  `aRedactedFieldCannotESCAPETHROUGHAPATCHEITHER` (the diff, where a re-read field would escape after
  the row is already on screen), and the real-OSHI smoke test (that the getters are not called).

## Metadata: `demo-system.json`

Bundled beside `demo.json` in `webui-monolith-app`; served under a new **`demo-system`**
Spring profile (`application-demo-system.yaml`,
`webui.metadata.bundled: /metadata/demo-system.json`). `DevMetadataController` extends its
guard to `@Profile("dev & !demo & !demo-system")`; **`DevWorkspaceController` deliberately
stays `dev & !demo`** — i.e. enabled under `demo-system` — giving the system e2e the
per-test `/dev/workspace/reset` fixture the demo suite lacks.

Slice-1 definition (metadataVersion 1.2): app `{id: "demo-system", version: "1.0.0", title:
"SolisCode System Demo"}` (`/app/id` and `/app/version` are validator-required); one
dataSource `{id: "system-info", plugin: "soliscode.system", adapterGroup: "monolith", config:
{sampleIntervalMs: "1000"}}` (string-valued config, per the reconciler); one source table
`processes` (columns above, key `["pid"]`, `requiredRoles`); one panel `panel.processes` — a
table view over `processes`, default sort `cpuPercent` desc (a supported table-view surface —
honored by the interpreter, **not** publish-validated: a typo'd column no-ops silently),
columns sized for name/cpu/rss; menus empty (panels open via the catalog dialog).

## Monolith serving path: metadata-driven source tables

`MarketDataBackend` today hardcodes its served tables (`prices`/`blotter`/`ohlc-bars` + the
static `tree`) and their `ColumnSchema`s — with a standing note that the Metadata Service
should replace the hardcoding. Slice 1 takes the first step: **at startup**, the backend
derives its bus-fed served set from the active definition — every `type: "source"` table
whose dataSource's `adapterGroup` is the monolith's gets a feed, a demand entry, and a
`TableHandle` whose schema is built from the metadata columns (the doc-07 column types map
1:1 onto protocol `ColumnType`). Resulting served sets, stated per profile:

- `dev` (dev-harness): `prices`, `blotter`, `ohlc-bars` — **unchanged** (the dev-harness
  declarations match the hardcoded schemas exactly; the derivation is a true no-op here).
- `demo`: `prices`, `blotter` — **narrowed by design**: `demo.json` declares no `ohlc-bars`
  table, so `SUBSCRIBE ohlc-bars` becomes `UNKNOWN_TABLE` instead of an empty table. No demo
  panel binds it; the narrowing is a correctness fix, and it is a behavior change, not a
  no-op.
- `demo-system`: `processes`.

The static `tree` fixture is **gated on the active definition declaring a `tree` source
table bound to an out-of-group source** (the group-less `src.simulator` placeholder; its
schema derived from that declaration, seeding unchanged) — it follows the metadata, so
`demo-system` does not expose an undeclared table, and a hypothetical in-group `tree` is an
ordinary served table, not the fixture.

**Failure behavior**: the derivation **fails fast at startup on a broken definition** — a
declared column type that doesn't map, or an in-group table bound to a missing dataSource,
aborts boot with a message naming the definition and table (consistent with
`MetadataService.publishBundled`'s fail-fast). A **legitimately empty** in-group set (an app
with no streaming tables) logs and serves nothing — it is not an error. The derivation
applies the same predicate as `MetadataSourceReconciler` (a keyless in-group table is
skipped, not fatal), so the two sides never disagree about what "served" means.

**ADR-0021 relationship**: this partially fulfills O4 ("new tables appear without client
redeploy") — the served set now follows metadata, but is **frozen at boot**: a republish that
adds a source table still yields `UNKNOWN_TABLE` until restart (unchanged from today).
Republish adoption of the served set — feeds/demand/handles reconciling live, with the
issue-#45 subscription-layer STALE path for schema changes — is the recorded follow-up.

## Client

No new packages. Two changes:

- **`client/apps/demo` defaults** *(superseded by ADR-0049, #282: the client has no app-id maps;
  each definition declares its own `defaultWorkspace` and `chrome.eventLog`, 1.24)*: originally
  `DEFAULT_PANELS`/`DEFAULT_LINK_CHANNELS` became maps keyed by
  `metadata.definition.app.id` — `demo` → the Market first-run layout + its first-run links
  (unchanged); `demo-system` → `['panel.processes']`, no link seeding; **unknown app id** (e.g.
  the dev-harness definition) → no defaults, empty layout + catalog. The HELLO
  `clientApp: 'demo'` value deliberately stays constant — it identifies the shell binary, not
  the served app.
- **Workspace scoping (small framework change, `@soliscode/app-shell`)**: the shell today
  saves/loads the constant workspace id `default`, while settings and themes are already
  app-scoped — so flipping one origin between `demo` and `demo-system` would restore the
  Market layout into the system app (panels mount blank on unresolved ids). **Only the
  persisted document id passed to `workspaces.save/load` becomes `${appId}:default`**; the
  `DEFAULT_WORKSPACE_ID` constant keeps its value as the cross-window **scope token** (it
  feeds dialog/registry/saver-role/identity scopes and the `swp:${appId}:${workspaceId}`
  Web-Lock keys, which are already app-scoped by construction — rescoping those would orphan
  epoch keys and double-scope the strings). Existing `default` documents are orphaned
  (dev-only, in-memory store today — acceptable; recorded rather than migrated).

**E2E**: a second Playwright config in `client/apps/demo` (`playwright.system.config.ts`,
`pnpm e2e:system`) with its **own `testDir` (`e2e-system/`)**, booting the monolith with
`dev,demo-system` (+ the native-access flag) and asserting: the processes grid renders with
rows, `pid`/`name`/`cpuPercent` columns present, and rows update across a sample tick
(1 s shipped interval). Sort assertions pin to a stable ordering (`pid`) or assert
non-increasing `cpuPercent` within a single rendered frame — never across ticks. Both configs'
monolith `webServer` entries set **`reuseExistingServer: false`** (a leftover server from the
*other* profile must be a fast failure, in both directions); the suites share ports (the shell
share a gateway port) and run sequentially. The port itself is no longer hardcoded: it comes from
`SC_E2E_SWP_PORT` (default 8080), which the harness passes to the server and both Playwright configs
pass to the client build (#219).

## Failure modes

- **Privilege-limited fields**: on hardened OSes some fields come back empty/zero without
  elevation (`user`, occasionally `rssBytes`). Columns render the empty value; no row is
  dropped for it.
- **Sampler failure**: an OSHI exception fails that sample only — logged, health `DEGRADED`
  after 3 consecutive failures, recovering on the next good sample. The subscription is not
  torn down.
- **Sweep overrun**: see the overrun guard above — `DEGRADED` + log, never overlapping runs.

## Performance notes

Sweep cost is a **measured acceptance criterion of the slice** (log the sweep duration;
assert it stays under the interval on the dev machine), not an assumed number — full
process-table sweeps on commodity hardware are typically milliseconds-to-tens-of-milliseconds
against a 1–2 s interval, and the overrun guard covers the exception. All sampling runs on
the host scheduler pool, never on a transport thread. Downstream, conflation (ADR-0014)
handles the per-sample patch batch like any other source traffic.

## Slice 2: machine performance graphs (`cpu` + `memory` tables, streaming charts)

Two more tables on the same source and sweep interval, and two chart panels over them. The
existing chart bindings ([features/charts](../features/charts.md) T5/T9/T10) already cover the
shapes needed — a keyed table whose rows update each sweep streams into per-key *append* series
via `seriesKey`, exactly the Market price-chart pattern — so slice 2 is plugin tables +
metadata, no chart-engine changes. What it *validates* is that fan-out on a non-financial 1 Hz
source; formatting gaps it surfaces (byte-scaled y axes, percent axis bounds) are follow-up
work to record on the #113 umbrella as they are confirmed — charts.md carries no such
findings today, and this slice adds none.

- **`cpu`** — key `["core"]`; columns `core` (string: `total`, `cpu0`…`cpuN`), `percent`
  (float64), `sampleTime` (timestamp, wall-clock micros at the sweep — the time x-axis, the
  prices `lastUpdate` convention). `CpuSample(core, busyTicks, totalTicks)` carries
  **cumulative** tick counters; the plugin computes `Δbusy/Δtotal × 100` between consecutive
  sweeps (`0` on first sight or `Δtotal ≤ 0`), and per sweep patches `percent` + `sampleTime`.
  The OSHI sampler sums the tick categories (busy = total − idle − iowait) — representation
  knowledge, not delta logic.
- **`memory`** — key `["id"]`; two rows, `physical` and `swap`: `id`, `totalBytes`,
  `usedBytes`, `availableBytes`, `sampleTime`. `MemorySample(id, totalBytes, availableBytes)`;
  `used = total − available` computed in the plugin (the sampler normalizes swap to the same
  shape).
- **Seam refactor**: the three per-table sampler interfaces collapse into one
  `SystemSampler { processes(); cpu(); memory(); }` (single OSHI-backed implementation holding
  one `SystemInfo`; one deterministic fake). Same lazy-native rule: constructed only in
  `start()`.
- **Health counters move per-subscription** (the recorded slice-1 constraint): each
  subscription owns its failure streak + overrun state; `health()` reports the worst state
  across active subscriptions (still cheap and non-blocking) — one table's healthy sweep no
  longer resets another's streak.
- **`subscribe()` dispatches by table id** (`processes` | `cpu` | `memory`; unknown still
  throws), mirroring the simulator's multi-table shape.
- **Metadata**: `demo-system.json` adds the two tables and two panels — `panel.cpu` (chart,
  `line`, `xAxis: sampleTime/time`, `seriesKey: core`, series `percent`, **explicit
  `seriesCap: 129`** — the subscribe window is the first N rows in record-key order, and the
  default 64-row window would drop a series on a 64+-core host; 129 covers 128 cores plus
  `total`. *(Corrected in slice 4: this originally reasoned from `total` sorting after `cpu*`
  in bare-key order. Since `cpu` became a derived table its keys are the aggregate's
  length-prefixed encoding — `s4:cpu0`, `s5:cpu10`, `s5:total`, `s6:cpu100` — under which
  `total` sorts at position ~101 on a 128-core host, not last. The cap is still right; the
  reason is now "one row per core plus `total`", not where `total` falls.)* — and
  `panel.memory` (chart, `area`,
  `seriesKey: id`, series `usedBytes`). First-run defaults for `demo-system` become
  `['panel.processes', 'panel.cpu', 'panel.memory']` (panel ids — the shell's default-layout
  keys, not table ids).
- **E2E** (`e2e-system/`): open both chart panels; assert the chart surface renders, the cpu
  legend contains `total` plus at least one per-core series, the memory legend contains
  `physical`/`swap`, and the view survives two sample ticks without error.

## Slice 2b: the Gauges panel (#123 consumer, #132 dial labels)

The gauge chart type's demo consumer, landing with #123: **`panel.gauges`** ("System Gauges"),
the demo's first **multi-view panel** — a row-split layout tree of two `gauge` views. Each view's
declared `title` is its region's name: since #132 the DIAL draws it (the deliberately mismatched
`titlePosition` per dial exercises both placements in one screen, and the e2e asserts the painted
geometry of each), while the framework's caption band drops to accessible-name-only — which is why
this document is at `metadataVersion` **1.5**.

- **CPU** — `{table: cpu, gauge: {keyValue: "total", column: "percent"}}` (0–100, unit `%`),
  `titlePosition: "bottom"`.
- **Memory** — `titlePosition: "top"`, `{table: memory, gauge: {keyValue: "physical", column: "usedPercent"}}`: a NEW
  plugin-computed float64 column on the memory table, `used/total × 100`, `0` when
  `totalBytes ≤ 0` (the swap row on swapless hosts — same degenerate-case rule as cpu), riding
  the existing per-sweep usage patch. A `derive` virtual table over `memory` could compute this
  in metadata instead; the plugin column is chosen for slice simplicity and because it is
  genuine source data — the vtable alternative is noted, not needed.

demo-system.json moves to metadataVersion 1.3 (the gauge binding). First-run defaults gain the
panel (processes, cpu, memory, gauges). **Restart required**: the monolith's served schemas are
boot-frozen (§serving path) — the new column + metadata apply on the next start, never to a
live republish (plugin and metadata ship together in the monolith bundle, so ordering is
atomic).

## Slice 3: the Memory by Process panel (#124 consumer)

The pie chart type's demo consumer, landing with #124: **`panel.memory-pie`** ("Memory by
Process") — a `pie` view over a NEW `groupBy` **aggregate virtual table**
(`memory-by-process`: `sum(rssBytes) group by name` over `processes`, re-keyed by `name`), so
one slice per application NAME with honest, unique labels (the raw table would render several
`chrome` slices — pie.md T18's identity rule). Binding
`pie: { category: "name", value: "rssTotal", limit: 10 }`; top-N membership rides the
server-sorted subscription window. Metadata-only — no server changes; the panel also gives the
demo-system app its first VIRTUAL-table consumer (the Market demo already ships
`top-of-book`). The vtable's own checks run at metadata RECONCILE (pipeline compile), not
publish — and the pie's column checks skip virtual tables — so a typo'd aggregate ships
publish-clean and surfaces as the pie's explicit no-data state (the T18 degenerate rule). demo-system.json moves to metadataVersion 1.4; the
panel joins the first-run defaults (a five-panel tiling — accepted density; slice values read
through the tooltip). E2E: the panel asserts ≥1 slice per view and the slice set surviving two
sample ticks. Restart required, as ever (§serving path — boot-frozen schemas).

## Slice 4: time-series history tables (#136)

Charts start EMPTY and fill one sample at a time, because the server holds no history: `cpu` is
keyed by `core` — one row per core, patched each sweep — and the BROWSER accumulates the points as
that row changes. A plugin-side replay cannot fix that: conflation collapses repeated updates to one
key down to the latest by design, so 300 historical readings for `cpu0` would arrive as one row.
History has to be **rows**, which means a different table shape.

**The shape** (the virtual-table model doing what it was built for):

- **`cpu-history`** — what the sampler actually writes: one row per core per sample, columns
  `sampleId, core, percent, sampleTime`. **`memory-history`** mirrors it with
  `sampleId, id, totalBytes, usedBytes, availableBytes, usedPercent, sampleTime`. Note `sampleTime`
  survives as a column in its own right even though it is also half the key string — it is the `by`
  column. The key is a **synthetic single-column `sampleId`** (`"<core>@<sampleTime>"`, and
  `"<id>@<sampleTime>"` for memory), deliberately NOT named `id`: `memory` is already keyed `["id"]`
  where `id` carries the pool name, and that name is load-bearing twice on the client — `panel.memory`
  declares `seriesKey: "id"` and the memory gauge's server-side filter column is derived from
  `memory.key[0]`. Renaming the pool column instead would silently break both. Nor is it a declared
  composite key: nothing
  in the system derives meaning from a multi-column key (`ViewInstance.range`/`locatePrefix`, the
  sort tiebreak, selection and the grid all treat a record key as an opaque string; the only readers
  are the interpreter's `key[0]`, a column NAME, and the reserved `row.key` action bind), while a
  composite key would make this the repo's first and force a third key encoding — the SQL plugin and
  the view engine already hand-roll two different ones, and the engine's is package-private and
  unreachable from a plugin module. `TableSpec.of` also types every key column `STRING`, which a
  declared `(core, sampleTime)` key would misdeclare.
- **`cpu`** — a VIRTUAL table over it: `groupBy: ["core"]` with `last(of: <column>, by: sampleTime)`
  per value column, yielding exactly one row per core. The gauges and the CPU chart keep binding a
  table of the same name, shape and cadence. `memory` follows the same pattern, grouping by `id`.

`by: sampleTime` is REQUIRED here, not optional: an arrival-ordered `last` is unspecified across a
reseed (view-engine.md §Indexed aggregates), which would let a reconcile hand the gauges an
arbitrary sample. `last(of: sampleTime, by: sampleTime)` is legal (`by == of` degenerates to `max`)
and is how the derived table keeps the x column the chart reads. Declaring the aggregates in the
order `percent`, `sampleTime` reproduces today's announced column order exactly.

**`sampleTime` must become monotonic.** It is `System.currentTimeMillis()` today, and an NTP step
moves it backwards — under `last(by: sampleTime)` that pins the dial to a future sample until the
wall clock catches up, and a repeated value silently OVERWRITES a distinct sample rather than adding
one, because it is half the row key. The sampler therefore anchors wall-clock once at `start()` and
advances it by the `nanoClock` delta it already injects, so the emitted `sampleTime` never goes
backwards within a source's tenure. (This is a different question from the micros carrier
convention above.)

**The bound is the plugin's** (#135/#136 decision): the sampler deletes rows older than the window
it promises. Concretely: **`historyWindowMs`, default 600_000 (10 minutes)**, matching the
`historyDepth`/`maxPoints` of 600 the cpu panel already ships at 1 Hz — the client keeps 10 minutes,
so the server promising the same is the coherent pair. It lives in the metadata `dataSources[].config`
block beside `sampleIntervalMs`, is validated `>= sampleIntervalMs`, and is NOT patchable (the
descriptor declares no patchable keys, so changing it restarts the source — see the restart rule
below, which is precisely why that matters).

Two edges the implementation pins, neither decidable from the sentence above. The validation is a
**floor with a warning**, not a rejection — matching how `sampleIntervalMs` already clamps, and
keeping a mis-set window from failing a source outright. And the window's trailing edge is
**exclusive**: a sample exactly `historyWindowMs` old is the window's last member, not the first one
out. Evicting it instead would, at the floor (window == interval), drain a single-member group to
empty for the instant between the eviction and that sweep's own row — and the aggregate publishes
that as a group `Delete`, i.e. the derived dial would blink to awaiting once per sweep.

The cost is charged three times per retained row — the adapter's last-value cache, the UI-server's
materialized table, and the aggregate's per-row member — for roughly 7,800 cpu and 1,200 memory rows
at the 10-minute default and 1 Hz. The aggregate's INDEX cost is per indexed aggregate, not per row:
`AggregateOperator` files one entry per row per `last`, so `cpu`'s two (`percent`, `sampleTime`) and
`memory`'s five come to ~15,600 and ~6,000 entries. Retention deletes also roughly DOUBLE the derived
table's emission rate, because the aggregate publishes a full-row upsert per input delta including
removals.

**The bound fails open across a source restart unless the plugin says so.** A sweep ledger lives on
the subscription instance, and a supervised restart or any config change builds a fresh one, while
the UI-server's materialized table is long-lived and is never told a source restarted. With
single-row-per-core tables that self-heals (the same keys are overwritten); with a history table the
pre-restart keys are unreachable — the new ledger cannot even enumerate them — and leak permanently
into the materialized table, the aggregate's member map and its index. So a history subscription
**emits `onClear()` as its first act on (re)subscribe**: the plugin's promise covers only what it
currently holds, and history is therefore **adapter-tenure-scoped**. The corollary is worth stating
plainly: a source restart (and, on the two-tier path, an adapter failover re-snapshotting from an
empty last-value cache) starts history empty again.

**Where "behaves as today" is exact, and where it is not.** Three deltas, each accepted knowingly:

- **A vanished core/pool must still vanish immediately.** Today the plugin deletes a core's row the
  sweep it disappears, and `memory` mirrors that pass for a pool that goes away (a swapless host);
  an aggregate only deletes a group when its LAST member leaves, so over retained history the
  derived row would linger for the whole window with a frozen value and a stale `sampleTime`. The
  sampler therefore deletes that key's **history rows** too — for a vanished core AND a vanished
  memory pool — which empties the group and restores exact delete semantics. The trade: that key's
  trailing history goes with it.
- **A stalled sampler behaves differently, and the two stall shapes differ from each other.** The
  retention sweep runs **unconditionally on every tick**, independent of whether sampling succeeded:
  a promise of "at most `historyWindowMs` of history" must not be suspended by a sampler fault, and
  the guarded sampler call returns early on failure, so a sweep written after it would never age
  anything out. Consequently a **throwing** sampler ages its group out over the window and the dial
  returns to awaiting (today it would freeze on the last value indefinitely), while an **empty
  sample list** is "every key vanished" and removes those rows at once by the rule above. Both are
  defensible; both are changes, and the gauge e2e should not be surprised by either.
- **First-sweep/awaiting is preserved**: the first sweep writes a history row with `percent = 0`
  exactly as today, so the dial's awaiting → first-value transition is unchanged.

**Record-key ORDER changes, and two recorded rationales go stale with it.** The derived table
re-keys through the aggregate's composite encoding, so `cpu`'s keys become type-tagged
(`s4:cpu0`, `s5:total`, …) rather than the bare `cpu0`/`total`. Slice 2's `seriesCap: 129`
justification above ("`total` sorts after `cpu*`, so a 64-row window would drop it") and the same
reasoning in the gauge e2e no longer hold under length-prefixed ordering — both must be corrected in
this slice's MR. The gauge itself is unaffected (its FILTER is the binding, not the window), and
legend labels are unaffected (series identity comes from the `core` column value, not the key).

**Two answers this slice owes.** The gauges' subscription cost is **unchanged**: their
`filter + [0,0]` window is a view over the vtable's OUTPUT (13 rows), never over the history table —
the instinctive worry that they now filter thousands of rows is wrong. And **#130**: this changes
`cpu`'s producer from a bus-fed source feed to a vtable tap, and its deltas from patches to full-row
upserts. The view-side path is identical either way, so this neither fixes nor breaks that
starvation bug — but it does invalidate its bisect baseline ("main's `demo-system.json`, no
aggregate vtable"), so either #130 lands first or its investigation re-baselines.

`demo-system.json` moves to **metadataVersion 1.6** (the indexed aggregate functions are fenced
there). The client's gates are `>=` comparisons, so the gauge, pie and `titlePosition` features
declared at 1.3–1.5 keep working at 1.6. Two consequences of `cpu`/`memory` becoming virtual are
also worth recording: publish-time validation of the gauge bindings' column existence/type **stops
firing** (the validator indexes column types for source tables only — the same trade already
recorded for the pie), and the chart's time axis now depends on #111's runtime schema fallback,
since a virtual table declares no columns for the interpreter to resolve `microsToMillis` from.
The new tables take `requiredRoles: ["system.read"]`, the same posture as every other table here.

**Two slices**, because the second is a client feature and the first is server-only:

- **4-1 (server)**: the plugin emits the history tables (with the monotonic clock, the retention
  sweep, the vanished-core deletion and the on-subscribe `Clear`), and `cpu`/`memory` become virtual
  tables derived with `last`. Every panel behaves as today, subject to the three deltas above, and
  the history table simply EXISTS and is subscribable. Mechanically: `SystemInfoPlugin.subscribe`
  switches on table id and THROWS for unknown ids, so it gains the history ids and loses the ones
  that became virtual; `ServedSourceTables` derives the served set from metadata `type: "source"`,
  so a table that becomes virtual drops out automatically and is registered by `VirtualTableService`
  instead.
  *Tests*: fake-sampler unit tests for row-per-sample emission, retention deleting at the boundary,
  the on-subscribe `Clear`, a vanished core AND a vanished memory pool each removing their history,
  a THROWING sampler still ageing its group out over the window (the retention sweep runs
  unconditionally),
  and monotonic `sampleTime` across a simulated backwards clock step; monolith tests that the
  derived `cpu` and `memory` reproduce their source tables' rows INCLUDING the delete-when-drained
  case; and the existing `charts.spec`/`gauges.spec`
  passing unchanged (asserted, not assumed — legend names come from the `core` column and the gauge
  filter still resolves).
- **4-2 (client)**: charts **backfill** from the history table once, and keep streaming the derived
  table. See §Slice 4-2 below — the shape changed at the design gate, and the paragraph this replaced
  (charts binding the history table *continuously*) is recorded there as the rejected option.

## Slice 4-2: chart history backfill (#136)

A chart bound to `cpu` opens EMPTY and accrues one point per second, because the client's only source
of past values is having watched them go by. The history table now holds them — but a chart cannot
subscribe to it continuously, for two reasons measured at the gate, not assumed:

- **A rank-ordered subscription is the wrong primitive for an append-only table.** `WindowDiffer`
  emits one `Move` per rank-shifted row per diff cycle, and a time-ordered window over a table that
  gains rows at one end and loses them at the other shifts *every* rank in the window on *every*
  tick — ~1,000 Moves/sec at a 1,000-row window, for a consumer that never reads rank. Conflation
  coalesces a key's moves to the net move; it does not remove them.
- **A positional viewport cannot express "N points for each of M series."** `[first,last]` is over
  the whole table's rank order, so N points × M series needs an M×N-row window: the cpu chart's
  `seriesCap: 129` × `maxPoints: 600` would be 77,400 rows for a subscription that today costs 129.

So the live binding is **unchanged** — the derived 13-row `cpu`, one row per core, exactly as it
streams today — and history arrives as a **one-shot backfill**: a transient SUBSCRIBE to the history
table sorted `sampleTime desc`, harvested once, then UNSUBSCRIBEd. The window is one page,
`[0, maxViewportRows-1]`; note `ResumableSession.mapViewport` **clamps** an over-large viewport
rather than rejecting it, so asking for more than the server's cap silently yields the cap. At the
1,000-row default that is ~77 s of history across 13 cores, and ~8 minutes across the 2 memory pools
— the depth is self-balancing in the series count, which is not known at config time. **Paging to
the full window is #137's job**, not this slice's: the range control is what makes "show me more
history" a user act rather than a fixed cost paid on every panel open.

**The history table is derived, not declared.** No new metadata field: `cpu` is *already* declared as
a single-stage `aggregate` over `cpu-history`, so the relationship is in the document. When a chart's
bound table is virtual with one `aggregate` stage whose aggregates are all `last`, the chart's
`seriesKey` equals the `groupBy` column, and the chart's x and y columns are `last` outputs, then
each history row **is** a past row of the derived table by construction — the same series, which a
declared `historySource: {table}` field could not guarantee (it could name a table that disagrees).
Any of those conditions failing means no backfill and a chart that behaves exactly as today.

One limit the rule cannot check, stated rather than glossed: if two rows of a group **tie** on `by`,
the server breaks the tie by arrival sequence, which the client cannot reconstruct — so the point
seeded at that x is one of the tied observations, not necessarily the one the derived table
published. Every seeded point is still a real observed value at its own x; a tie costs the guarantee
that the seeded series is *identical* to the one the chart would have accumulated. Keying a history
row by `(group, by)` — which the demo's `sampleId` does by construction — makes ties impossible, and
is the shape to prefer for any table meant to be backfilled from. An explicit field is the right answer only if a history source ever needs to be something the
pipeline does not already name.

**Ordering is the trap.** `SeriesBuffer.push` in `append` mode DROPS any `x < last.x` and counts it in
`outOfOrderDrops` — so backfill points arriving after a live point would be silently discarded *and*
would light up a real diagnostic. Backfill therefore does not go through `push` at all: `seed()` is a
separate one-shot contract that merges by x, keeps the live value on a collision (live is
authoritative), sorts ascending, and trims to the ring — and never touches the drop counter. Two
further consequences: the harvest retains **rows**, not points, so a re-render that resolves
`xAxis.microsToMillis` differently re-derives its points with the right conversion; and the seed is
**epoch-scoped** — a gap re-snapshot clears every buffer by design (no mixed-epoch series), so the
backfill re-runs on the live channel's re-`SUBSCRIBED` rather than being replayed from a stale cache.

**The time axis now resolves statically, and that is not a tidy-up.** #111 resolves
`xAxis.microsToMillis` from DECLARED column types and falls back to the runtime SUBSCRIBED schema
when a virtual table declares none. A `last` aggregate is the case that fallback should never have
had to handle: the x column is carried unchanged from a source table that DOES declare a type, so
the interpreter now looks through `columnOf` to resolve it. The fallback amends the config and
RE-INITS the chart — and until it lands the first points are pumped unconverted — so a chart that
could resolve statically was painting one frame 1000× off the axis and then rebuilding its series,
with a window where the chart momentarily has no series at all. Measured, not theorised: a probe of
the demo cpu panel caught the first paint at `1786723670806136` (raw micros) before the re-init
brought it back to millis. The runtime fallback stays for tables that genuinely have no declared
type to resolve against.

Backfill is scoped to the **`seriesKey` fan-out** (what both demo charts use). The fan-out builds a
value's feeds lazily on reconcile, so a harvest can land before the feed exists: the controller holds
the rows per value and drains them when the feed is built. The store's O(rows)-per-notify re-pump is
untouched and stays out of this path — a backfill that went through `store.series()` would re-push
every harvested row on every notify.


## The Chart Types panel (#280 consumer)

**`panel.chart-types`** ("Chart Types", opened from Add panel: it is deliberately not in the first-run `defaultWorkspace`, whose layout the other e2e-system suites assert) is the running consumer of
the metadata 1.30 chart options, one view each in a 2 × 2 layout, all declared in metadata alone:

| view | table | what it exercises |
|---|---|---|
| `memory-stacked` | `memory` | a stacked area (line-bar-area.md T26): used bytes by kind, `physical` and `swap`, fanned out by `id` and aligned onto one x grid. History-backed (`memory` is a lone `aggregate` over `memory-history`), so the backfill is aligned too |
| `memory-dual` | `memory` | a second y axis (T27): used bytes on the left, used percent on the right, both axes named |
| `process-scatter` | `processes` | a scatter (scatter.md T28): resident memory against CPU, one point per process, labelled by name |
| `rss-histogram` | `processes` | a histogram (histogram.md T29): resident memory per process in 32 bins over a fixed 0..1 GiB, so a process above 1 GiB shows in the T30 note |

The document moved from metadata 1.26 to 1.30 for it; the intervening minors' rules (1.27–1.29) needed
no change to it (`BundledMetadataValidityTest`). Per-core CPU is deliberately not the stacked
consumer: the `cpu` table's `total` row would stack on the cores it already sums. The e2e suite is
`e2e-system/chart-types.spec.ts`.

## The CPU Heatmap panel (#126 consumer)

**`panel.cpu-heatmap`** ("CPU Heatmap", opened from Add panel, not in the `defaultWorkspace`, for the
Chart Types panel's reason) is the running consumer of the metadata 1.31 `heatmap` chart
(features/charts/heatmap.md T31): one view over **`cpu-history`** directly, `x: sampleTime`, `y: core`,
`value: percent`, a fixed `0..100` scale. No virtual table is needed: `cpu-history` already holds one row
per core per sweep with every core of a sweep stamped with the same `sampleTime`, which is a matrix. The
x-descending row window keeps the newest `1000 / (cores + 1)` sweeps (host-dependent: about 90 at 1 Hz
with 10 cores plus `total`), and once the retained history outgrows the window the T30 note reads
"1,000 of *n* rows". The document moves to metadata 1.31 for it; the 1.31 rules need no other change to
it (`BundledMetadataValidityTest`). The e2e suite is `e2e-system/cpu-heatmap.spec.ts`, and it asserts only
host-independent facts (heatmap.md §Consumers).

## The CPU Load panel (#278 consumer)

**`panel.cpu-load`** ("CPU Load", opened from Add panel, not in the `defaultWorkspace`) is the running
consumer of the metadata 1.32 `kpi` view type (features/kpi-tile.md): the total CPU load as one number,
with a trend line of its last 120 sweeps. It binds **`cpu-total-history`**, a virtual table that filters
`cpu-history` to `core == 'total'`, so the window sorted by `sampleTime` (newest first) holds one series:
`value: percent`, `time: sampleTime`, `suffix: "%"`, one decimal, no change line (the table has no
reference column), and `goodDirection: down`. The document moves to metadata 1.32 for it. The e2e suite is
`e2e-system/cpu-load.spec.ts`: it asserts the value's form and that the trend draws once two sweeps
have arrived, never a host-dependent number.

## The Process Notes panel (#279 consumer)

**`panel.process-notes`** ("Process Notes", opened from Add panel, not in the `defaultWorkspace`) is the
running consumer of the metadata 1.33 `markdown` view type (features/markdown-panel.md): the selected
process as a short Markdown note, a heading with its name, then its PID and user as code spans. The
name is inside a code span too, because the CEL here has no string `replace` to escape it: a code span
keeps `*`, `_` and `[` literal and turns a line break into a space. A name containing a backtick can
still end the span early; the panel then shows that text as Markdown, which is safe (no HTML sink). It binds
**`process-notes`**, a virtual table over `processes` whose `derive` builds the `notes` string with CEL
string `+` from stable fields only (`name`, `string(pid)`, `user`; not `cpuPercent`, which changes every
sample and would rebuild the panel each sweep). A `resubscribe` consume on `org.soliscode.process` scopes it
to the selected process. Until a process is selected (or after it is unlinked) the subscription is
unscoped, so the panel shows the note of whichever process the server's unsorted window holds first:
the linking semantics every resubscribe consumer has (ADR-0050), recorded rather than hidden (#363). The document moves to metadata 1.33 for it. The e2e suite is
`e2e-system/process-notes.spec.ts`: it links the panel to Processes, selects a process, and asserts a
rendered heading (no raw `###`) and the PID code span, then that selecting another process replaces it.

## Later slices (roadmap, not designed here)

5. **More tables** — filesystems, network interfaces, JVM runtime — exercising column formats
   (rates, bytes, percentages) and derived/virtual tables over live sources.
