# Releases

Every release so far is an alpha: SolisCode WebUI is before 1.0 (ADR-0056 D7). Since December 2026 the project is
at [github.com/soliscode/soliscode-webui](https://github.com/soliscode/soliscode-webui), its issues with the
numbers they had (#398).

Each release is `0.1.N` for every Maven artifact and every `@soliscode/*` package, tagged `v0.1.N` on
the commit its gates passed on. How to depend on one: [Installation](docs/user-guide/getting-started/installation.md).
How one is made: [tools/release/README.md](tools/release/README.md) and ADR-0043.

## 0.1.2 — 2026-11-15

Commit `85241bd736`, tagged `v0.1.2`.

- Maven: `com.soliscode.webui:<module>:0.1.2` (BOM `webui-bom:0.1.2`); the UI server is
  `webui-monolith-app:0.1.2`, a plugin bundle is `<plugin>:0.1.2:jar:plugin`.
- npm: `@soliscode/<package>@0.1.2` (12 packages, lockstep).
- Shell source: `git worktree add --detach <dir> v0.1.2` (docs/consuming/README.md).

### Caller-visible changes

#### Breaking: publish and boot now refuse

These refusals apply at every `metadataVersion` unless one is named, so an existing document can now
fail publish or boot.

- The `custom` and `editor` view types are withdrawn (#273, ADR-0045 D2).
- Core `chartType: "candlestick"` and the series bindings `ohlc` and `volume` are refused. Use
  `finance.candlestick` from the finance pack instead (#274).
- A form view must name a command (`config.command` or a top-level `command`). A non-string command
  is refused (#287).
- A `settings[].default` that its own declaration rejects is refused (#271).
- Chart column bindings must name an existing column of a renderable type. This applies to virtual
  tables too, and a non-string binding is refused (#272).
- Publish refuses every command declaration that the catalog compile refuses: 13 shapes that used to
  pass publish and fail later (#313).
- Theme tokens are restricted (#310):
  - a token name must match `--sc-[a-z0-9-]+`;
  - a value must be empty, a single `var(--sc-…)`, or a colour or px literal, at most 200 characters;
  - saved user themes that break the rule leave the picker but can still be deleted.

  Candlestick colours must be paintable (#309).
- Refused only from a given metadata version:
  - a bad table-view param control, from 1.26 (#323);
  - a param-scoped hierarchy table view, from 1.27 (#324);
  - a hierarchy `parentKey` that names no column, from 1.28 (#325).

#### Breaking: API

- `@soliscode/app-shell`:
  - `AppShellProps` drops `defaultPanels`, `defaultLinks` and `builtinEventLog`, which are now set
    in metadata (1.24, ADR-0049).
  - `AppShellProps` adds `packIndex?: string | false`.
  - It now depends on `@soliscode/panel-sdk`, and `echarts ^6.1.0` is a new peer dependency
    (#273, #274, #275, #282).
- `@soliscode/components` no longer exports `OhlcBinding`, `buildVolumeSeries` or `volumeSeriesId`.
  `@soliscode/theme` no longer exports `chartUpDownColors` (#274).
- `webui-protocol` (Java): the generated protobuf classes moved from `com.soliscode.webui.protocol.v1`
  to `com.soliscode.webui.protocol.generated.v1`. The wire format is unchanged (ADR-0051 D4, #330).
- Datasource SPI 0.6.0 (it was 0.5.0) (#318):
  - `PluginDescriptor` gains `ANY_PARAM = "*"` and `supportsParam(id)`;
  - the constructor throws if `entitlementParams` contains `"*"`.

  SPI parameters carry JSpecify `@Nullable` (#336, #339).
- `webui-metadata`: `MetadataRepository.publish` no longer has an overload without
  `ValidationInputs` (#272).

#### New packages and artifacts

There are now 12 npm packages (0.1.1 had 9). No Maven reactor modules were added.

- `@soliscode/panel-sdk` is the panel-pack contract: `definePack`, `PanelContext`, `MountPanel` and
  `parsePackDeclaration`. Its `./vite` subpath is the pack build preset and `./testing` is the pack
  test kit (#273, #276, #299).
- `@soliscode/app-schema` provides `app-definition.schema.json` (advisory), `appDefinitionSchema()`
  and the `soliscode-app-schema --pack <dir>` CLI. Publish ignores a document's `$schema` key (#277).
- `@soliscode/pack-finance` has no importable code: its `dist/` is the install directory
  (#274, #291, #295–#299). Its view types are:
  - `finance.candlestick`
  - `finance.order-book`
  - `finance.depth-chart`
  - `finance.time-and-sales`
  - `finance.depth-ladder`
- `com.soliscode.webui:webui-pack-finance:0.1.2:zip` is the same pack as a zip, managed by `webui-bom`
  (#291, ADR-0046).
- Released POMs now have the parent `com.soliscode:soliscode-parent:0.1.8`, which the release
  repository also carries. `webui-datasource-spi` and `webui-datasource-tck` now bring in
  `org.jspecify:jspecify` (#330, #345).

#### New features

- Metadata versions 1.22–1.31 are accepted:

  | Version | Adds |
  |---|---|
  | 1.22 | pack view types, `bind`, `options`, `settingDefaults` (#273) |
  | 1.23 | pack view command mappings (#299) |
  | 1.24 | `defaultWorkspace` and `chrome.eventLog` (#282) |
  | 1.25 | `onUnlink: keep` (#314) |
  | 1.26 | the table-view param control (#323) |
  | 1.29 | a command's `refreshes` (#316) |
  | 1.30 | scatter and histogram charts, stacked series, a second y axis (#280) |
  | 1.31 | heatmap (#126) |

- The UI server serves panel packs from `webui.packs.dir` (or `WEBUI_PACKS_DIR`) under `/packs`.
  Publish refuses a pack view type that is not installed (#275, #291).
- Pack panels can send application-mapped commands (contract 2). The depth ladder adds click-to-trade
  (#299, ADR-0048).
- `webui-plugin-rest` (#318, #329):
  - SNAPSHOT pull tables;
  - `{param}` templates in table and command URLs;
  - `principalParams` and `refuseScope`;
  - an endpoint's refusal is passed through, bounded;
  - `table.<id>.emptyOn` lists HTTP statuses that mean "no rows".
- `webui-datasource-simulator` (#294, #299, #302, #303):
  - new `book` and `trades` tables, with config `bookDepth`, `tradeHistory`, `bookEventsPerTick`,
    `tickSize` and `bookInstruments`;
  - `pricesFromBook`;
  - the command `cmd.limitOrder`;
  - `ticksPerSecond` is now clamped to [1, 1000].
- New client exports:
  - `@soliscode/connection`: `ConnFailure`, `MetadataFailedMessage`, `DECIMAL_COLUMN_TYPE` and
    `INT64_COLUMN_TYPE`;
  - `@soliscode/settings`: `valueMatchesDeclaration` and the `./values` subpath;
  - `@soliscode/theme`: `isTokenName`, `isTokenValue`, `MAX_VALUE_LENGTH` and `UnusableTheme`;
  - `@soliscode/expr`: `rootsOf`;
  - `@soliscode/components`: the scatter, histogram and heatmap bindings, `ChartYAxisSide` and the
    `ChartRowNote` helpers.
- Commands:
  - an int64 or decimal param accepts an exact string bound (#320);
  - a pack option named `command` stays an option (#290);
  - a toggle sends values typed by the command's declared params;
  - a param that cannot be encoded fails at once with `CLIENT_UNENCODABLE`, instead of waiting out
    the deadline (#321).
- A table view's param scope now rides the first SUBSCRIBE, so a master-detail list is never served
  unscoped (#317).
- A failed gap recovery is retried with backoff, and the table reads STALE until it recovers (#331).
- Observability (#266, #327, ADR-0044):
  - metrics `swp.handshake.refused{reason}` and `auth.failures{phase,reason}`;
  - audit records `auth.failure.window` and `auth.refresh.rejected`;
  - the monolith warns about a `dataSource` whose `adapterGroup` is not `monolith`.
- Logging (#261, #263, #264, #267):
  - the packaged monolith ships an SLF4J provider again (0.1.1 logged nothing);
  - plugins log through the host;
  - log lines that carry client text are escaped and bounded.

#### Protocol

SWP is still 1.21, with no new frames. The wire behaviour changes:

- HELLO `client.ver` carries the real release version (#251).
- A malformed frame closes the connection with 4400 before the handshake (#264).
- After the handshake, a malformed frame is answered `ERROR{MALFORMED}`, and the third one closes the
  connection with 4400 (#267).
- A different protocol major is refused with a message naming both versions (#319).

#### Install and upgrade (docs/consuming)

- Mirrors of the release repository must also carry `com.soliscode:soliscode-parent` (ADR-0051 D6).
- Do not reuse the repository id `webui-release` in your own POMs. The plugin template now uses
  `webui-plugin-release`, with its URL from `webui.release.repo` (#292).
- When building the shell, pass `SC_CLIENT_VERSION=0.1.N` or build from a clean tagged commit.
  The build refuses a value that contradicts the tag (#251).
- New §6, "Install panel packs" (#291):
  1. Unpack the `webui-pack-<id>` zips with `docs/consuming/pack-install/pom.xml` (since #377,
     `docs/user-guide/how-to/pack-install/pom.xml`), or copy
     `@soliscode/pack-<id>/dist`, into `webui.packs.dir`.
  2. Route `/packs/` to the UI server.
  3. Use packs from the same release as the UI server.
  4. Ship an app that uses a pack as a `file:` bundled document.
- A `dataSource` needs `adapterGroup: "monolith"` to start on the monolith. Changing it needs a restart
  (#322, #326).

### Issues

- #245 (lock-cycle)
- #251 (hello-version)
- #257 (flush-timer)
- #256 (auth-test-race)
- #258 (rebind-reauth-test)
- #259 (downgrade-replay-window)
- #255 (release-lock-takeover)
- #254 (process-detail-flake)
- #260 (live-pid-not-found)
- #261 (slf4j-provider)
- #262 (record-resnapshot)
- #263 (plugin-slf4j)
- #264 (hello-log-injection)
- #250 (monolith-jar-pick)
- #265 (table-status-flake)
- #266 (auth-failure-record)
- #267 (post-auth-log)
- #270 (public-release-plan)
- #271 (setting-values)
- #272 (chart-column-gate)
- #273 (panel-packs)
- #274 (finance-pack)
- #275 (pack-loader)
- #276 (pack-template)
- #277 (app-schema)
- #287 (form-needs-command)
- #291 (finance-pack-deployable)
- #292 (template-repo-id)
- #294 (sim-book-trades)
- #306 (atomic-rescope)
- #295 (order-book)
- #296 (depth-chart)
- #309 (candlestick-colours)
- #310 (theme-colours)
- #297 (time-and-sales)
- #298 (depth-ladder)
- #299 (click-to-trade)
- #282 (first-run-from-metadata)
- #300 (market-app)
- #314 (unlink-keep)
- #315 (firstrun-walk-budget)
- #313 (command-adapter-group)
- #320 (string-bounds)
- #302 (one-market-model)
- #303 (ticks-per-second-bound)
- #321 (toggle-param-encoding)
- #319 (version-refusal)
- #317 (table-view-params)
- #323 (table-view-param-control)
- #324 (table-params-hierarchy)
- #325 (hierarchy-parentkey-column)
- #288 (record-params-portal-key)
- #290 (pack-option-command)
- #322 (consuming-stale-plugin-para)
- #326 (consuming-adapter-group)
- #327 (warn-foreign-group-local-plugin)
- #316 (command-refreshes)
- #318 (rest-snapshot-templates-refusals)
- #329 (rest-empty-on)
- #330 (switch)
- #333 (sim-determinism-flake)
- #332 (ci-resolve-soliscode-parent)
- #335 (deadline-error-slot-leak)
- #331 (gap-recovery-retry)
- #337 (audit-sink-batching-docs)
- #336 (nullable-params)
- #339 (jspecify-mode)
- #280 (chart-types)
- #126 (heatmap)
- #345 (soliscode-parent-0.1.8)
- #346 (testcontainers-2)
- #347 (maven-310-repo-id)

### Gates (each passed on tree `f57689c9c5`)

- client-arch: 
- client-build:  Tasks:    17 successful, 17 total
- client-format: All matched files use Prettier code style!
- client-knip: 
- client-lint:  Tasks:    15 successful, 15 total
- client-test:  Tasks:    14 successful, 14 total
- client-typecheck:  Tasks:    27 successful, 27 total
- client-version-test: 
- e2e-demo:   9 passed (34.5s)
- e2e-demo-system:   40 passed (2.1m)
- e2e-dev-harness:   112 passed (5.0m)
- e2e-market:   5 passed (36.9s)
- enforcer-selftest: enforcer selftest: all checks passed
- monolith-jar-selftest: monolith-jar selftest: all checks passed
- pack-template: 
- plugin-template: 
- release-lock-selftest: lock selftest: all passed
- release-selftest: 
- security-csp: 
- security-lint-selftest: 
- security-sast:  • Findings: 0 (0 blocking)
- security-sast-test: 6/6: ✓ All tests passed
- server-license: BUILD SUCCESS
- server-verify: BUILD SUCCESS

## 0.1.1 — 2026-10-19

Commit `3c235063d8`, tagged `v0.1.1`.

- Maven: `com.soliscode.webui:<module>:0.1.1` (BOM `webui-bom:0.1.1`); the UI server is
  `webui-monolith-app:0.1.1`, a plugin bundle is `<plugin>:0.1.1:jar:plugin`.
- npm: `@soliscode/<package>@0.1.1` (9 packages, lockstep).
- Shell source: `git worktree add --detach <dir> v0.1.1` (docs/consuming/README.md).

### Caller-visible changes

None.

### Issues

- The first release: the issues before it are in the git log.

### Gates (each passed on tree `1cbd1015d1`)

- client-arch: 
- client-build:  Tasks:    13 successful, 13 total
- client-format: All matched files use Prettier code style!
- client-knip: 
- client-lint:  Tasks:    11 successful, 11 total
- client-test:  Tasks:    11 successful, 11 total
- client-typecheck:  Tasks:    22 successful, 22 total
- e2e-demo:   9 passed (1.3m)
- e2e-demo-system:   34 passed (2.8m)
- e2e-dev-harness:   97 passed (6.3m)
- enforcer-selftest: enforcer selftest: all checks passed
- plugin-template: 
- release-selftest: 
- security-csp: 
- security-lint-selftest: 
- security-sast:  • Findings: 0 (0 blocking)
- security-sast-test: 6/6: ✓ All tests passed
- server-license: BUILD SUCCESS
- server-verify: BUILD SUCCESS
