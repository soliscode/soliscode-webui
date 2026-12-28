# 16 — First public release

**Issue**: [#270](https://github.com/soliscode/soliscode-webui/issues/270) · **Milestone**: M8
([14-implementation-plan.md](14-implementation-plan.md)) · **Panel packs**:
[ADR-0045](../decisions/adr-0045-panel-packs-and-metadata-only-panels.md)

The release this document plans is an alpha, `0.1.N`: 1.0 is a later decision, the user's (ADR-0056 D7).

## Decisions taken (2026-10-22)

| Question | Decision |
|---|---|
| What does "public" mean? | **Both**: the source is open, and the packages are published to **npmjs** and **Maven Central**. |
| Where does candlestick live? | It moves out of core into the **finance** panel pack. |
| How are packs loaded? | **At client startup only.** Hot loading stays ADR-0021 Phase 3, gated on OQ11. |
| Which packs ship? | **Finance only.** |
| How do applications use a panel? | **From metadata alone.** An application names the panel type, the data subscription, the mapping of the data to the panel, and its default settings. It writes no client code. This holds for core and pack panels alike. |

## Goals

- **G1. Core panel set.** The panel types in the catalog below marked *core* ship in the framework,
  each usable from metadata alone (G2).
- **G2. Panels from metadata alone.** For every panel type, core or pack, an application declares:
  - the type;
  - the subscription: the bound table, plus view params where the type supports them (`table`,
    `record`) and linking for re-scoping (charts and pack types);
  - the mapping of columns to the panel's data slots;
  - its configuration;
  - its setting defaults.

  Publish rejects a declaration that cannot work:
  - a missing column;
  - a column of the wrong type;
  - an unknown option;
  - a setting default outside its declaration.

  It does so for source **and** virtual tables. A mismatch only the running data can show is reported
  *in* the panel, naming the slot and column, never as a blank panel
  ([ADR-0045](../decisions/adr-0045-panel-packs-and-metadata-only-panels.md) D5–D8).
- **G3. A published panel contract.** A versioned, documented contract for writing a panel type, in
  its own package. It comes with a pack template and a verification kit, the client counterpart of
  the data-source SPI, TCK and `tools/plugin-template`.
- **G4. One first-party pack, built on the public contract.** The finance pack (written here, released
  as its own artifact and installed like any operator pack, ADR-0046), starting with the
  candlestick moved out of core, and the new core view types (KPI tile, Markdown panel) are written
  against the public contract **only**. If they cannot be, the contract is not ready. The existing core
  views use an internal superset of it and prove nothing about it (ADR-0045 D4).
- **G5. An example application from metadata alone.** **Done** (#300/#301): `examples/market`, run by
  `pnpm market`, tested by the `e2e-market` suite. The M7 market app (plan task 25), built only
  from metadata and the finance pack, served by the **stock** shell entry. It ships as a document
  file under `examples/<app>/metadata/`, run with `webui.metadata.bundled=file:…` and the finance pack
  installed in `webui.packs.dir`: a bundled document never names a pack type (ADR-0046 D5), and
  `ExampleDocumentsTest` checks it publishes. Two things a served app needed were app code, and
  both moved into metadata in 1.24 (ADR-0049, #282):
  - **done:** the first-run layout and links (`defaultWorkspace`; the demo client's app-id maps are
    gone);
  - **done:** enabling the event log (`chrome.eventLog`, role-gated; the `builtinEventLog` prop is
    gone, amending ADR-0032 §5).
- **G6. Public distribution.** All of the following:
  - a license;
  - the packages on npmjs and Maven Central;
  - a getting-started guide;
  - contributor and security-reporting files.

  See *Publishing* below.
- **G7. Release-blocking defects closed.** See *Blockers* below.

## Panel catalog

Status as of 2026-10-28, established from `app-shell.tsx` `mountViewContent` (the view dispatch),
`interpreter.ts` `CHART_TYPES`, and, for the finance pack's rows, `client/packs/finance/pack.json`
(its declared view types) and `src/index.ts` (their mounts).

| Panel type | Where | Status | Release work |
|---|---|---|---|
| Data grid (`table`): sort, filter, search, column chooser, column groups, tree rows (`hierarchy`), row actions, inline edit | core | **have** | publish-time column checks (G2) |
| Record view (`record`): one row as label/value pairs | core | **have** | none |
| Form (`form`): command parameters as fields, validated, with the command lifecycle | core | **have**, partial | see *Forms* |
| Line, area and bar charts (`chart`) | core | **have** | **done** (#280): stacked series (T26) and a second y-axis (T27), metadata 1.30; publish-time column checks done in #272 (T9) |
| Pie or donut chart (`chart`) | core | **have** | none |
| Gauge (`chart`) | core | **have** | none |
| KPI or stat tile: one value, its change, a trend line | core | **done** (#278): `kpi`, metadata 1.32 | [features/kpi-tile.md](../features/kpi-tile.md); a declared core type on the public contract (ADR-0052) |
| Scatter chart | core | **done** (#280) | [features/charts/scatter.md](../features/charts/scatter.md), metadata 1.30 |
| Histogram | core | **done** (#280) | [features/charts/histogram.md](../features/charts/histogram.md), metadata 1.30 |
| Text or Markdown panel | core | **done** (#279): `markdown`, metadata 1.33 | [features/markdown-panel.md](../features/markdown-panel.md); a declared core type (ADR-0052) over a bound string column. Rendered from markdown-it's token stream with no raw HTML, images follow the asset-ref rule (ADR-0026), and links are limited to `https:` and same-origin paths. |
| Event log (`sc-event-log`) | core | **have** | **done** (#282): enabled from metadata, `chrome.eventLog` (ADR-0049) |
| Notification centre | core | **have** | none |
| Candlestick with volume | **finance pack** | **done** (#274): `finance.candlestick` | moved to the pack (ADR-0045 D9) |
| Order book | **finance pack** | **done** (#295): `finance.order-book` | [features/packs/finance-order-book.md](../features/packs/finance-order-book.md); its draw rule is shared by the book panels |
| Depth chart | **finance pack** | **done** (#296): `finance.depth-chart` | [features/packs/finance-depth-chart.md](../features/packs/finance-depth-chart.md); the order book's draw rule and colour helper |
| Time and sales | **finance pack** | **done** (#297): `finance.time-and-sales` | [features/packs/finance-time-and-sales.md](../features/packs/finance-time-and-sales.md); the `trades` table (#294) |
| Depth ladder | **finance pack** | **done** (#298): `finance.depth-ladder` | [features/packs/finance-depth-ladder.md](../features/packs/finance-depth-ladder.md); the `book` table (#294) |
| Code or text editor (`editor`, Monaco) | — | not built | **out of scope** (Phase 2/3). Publish accepts `editor` today and no client renders it, so it is removed from the accepted set (ADR-0045 D2). |
| Geographic, scientific and operations packs | future packs | — | out of scope for this release |

### Forms

The forms spec ([features/forms.md](../features/forms.md)) describes more than is built. What the
release needs, against what exists today (`grep` of `client/packages/*/src`):

| Feature (forms.md) | Status | Release |
|---|---|---|
| Field types T1, param-driven config T2, validation T4/T5, command lifecycle T7–T11 | built | keep |
| `onSuccess: reset \| close \| keep` (T8) | **done** (#281): read from the view, metadata 1.34 | ADR-0055 D6 |
| Sections and columns (T12) | **done** (#281): `config.layout.sections`, metadata 1.34 | ADR-0055 D5 |
| Cross-field rules (T6) | `visibleWhen` / `enabledWhen` built for **actions** only (`interpreter.ts:697-699`); `requiredWhen` not built anywhere; none for form fields | **done** (#281): on command params, the server enforcing `visibleWhen`/`requiredWhen`, metadata 1.34 (ADR-0055 D1–D4) |
| Edit an existing row: load a row's values into the form, then submit a command | **done** (#281): `table` + `params` + `config.load`, metadata 1.34 | ADR-0055 D7; the row comes through the record view's params (ADR-0033) |
| `persistDraft` (T14) | not built | out |
| Multi-step wizards, file upload | out of scope in forms.md | out |

## Publishing

Established by reconnaissance on 2026-10-22. What exists and what is missing:

| Item | Today | Needed |
|---|---|---|
| License | No LICENSE file anywhere. The root `pom.xml` declares Apache-2.0, `webui-bom` declares none, and no `package.json` has a `license` field. | A LICENSE file (Apache-2.0, as the POM already declares; confirm before release), and the license declared in every published artifact. |
| Client dependency license check | None: "pnpm-side enforcement … is added when the first runtime dependency lands" (the former `tools/license-check/README.md`) | One, since React, antd and ECharts are runtime dependencies of published packages. |
| Maven Central | Sources and javadoc jars exist (`consumer-artifacts` profile). The root POM has `<url>` and `<scm>`, and inherits `<developers>` (#398). No signing, no publishing plugin, no verified namespace. | Those three. The `com.soliscode` namespace needs verifying on Central. |
| npmjs | Nine `@soliscode/*` packages, not private, published only to the local Verdaccio (ADR-0043). No `repository`/`homepage`/`license`. The ADR-0043 registry design assumes a closed scope. | Claim the `@soliscode` org on npmjs; package metadata; revisit ADR-0043's closed-scope assumption for a public registry (a new ADR that amends it). |
| Release tooling | `tools/release/` publishes to `file://` Maven and Verdaccio only (`release.sh:107`). | A public publishing path, run from the same gates. |
| Outside-user docs | `README.md` (27 lines); `docs/consuming/README.md` is written against the local registries and lists "no JSON schema for the application definition" as a known gap. | Getting-started guide; application-author guide (plan task 29); the application-definition JSON Schema doc 07 already claims exists; CONTRIBUTING, SECURITY. |

## Blockers

Open issues proposed as release blockers (to be confirmed). Each stays its own issue; this list is the gate.

- ~~**#268**: audit events carry no source IP, though doc 09 says they do.~~ Done: session-scoped rows record their socket's source address, and `auth.failure.window` its top sources. `X-Forwarded-For` is trusted only through Tomcat's `RemoteIpValve`, which ships off; the `framework` strategy refuses boot (ADR-0053).
- ~~**#269**: forged key ids can spend the JWKS refetch budget so valid tokens are refused.~~ Measured: they cannot, except a token under a just-rotated key, for up to one 30 s window (ADR-0044, `key_not_found`).
- **#237**: two concurrent resumes can interleave replayed frames.
- **#194**: a hung plugin snapshot is unbounded, while the table reports LIVE.
- **#366**: a COMMAND built on an old metadata model (after a deploy's reconnect) is checked against the new catalog, so a command whose meaning changed can act on the wrong row (ADR-0055 D7).
- ~~**#200**: the REST plugin takes a decimal's scale straight from remote JSON.~~ Measured: it cannot. A number with an exponent or a fraction reads as a float64; a decimal comes only from an integer too big for a long, built at scale 0, and a response's numbers are bounded at 1000 digits (`RestPlugin.MAX_NUMBER_TEXT`).
- ~~**#253**: the license allowlist admits a non-OSI BSD variant.~~ Removed: `BSD License`, `The BSD License` and `GNU Lesser General Public License` named no variant. The allowlist itself is gone since: the parent's gate checks SPDX ids (ADR-0056 D4).

The MVP acceptance gate (doc 02 §MVP acceptance gate) and the M8 hardening task (plan task 28) still
apply as written.

## Out of scope

- Hot loading of packs, or of any client code (ADR-0021 Phase 3, OQ11).
- Packs other than finance.
- The `editor` view type.
- Pack-supplied server code. A pack is a client bundle and a manifest; a domain that needs server-side
  computation ships a data-source plugin (ADR-0009) or, later, a `TRANSFORM` (ADR-0021).
