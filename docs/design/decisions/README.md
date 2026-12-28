# Architecture Decision Records

ADRs record the major design decisions for SolisCode WebUI, the forces behind them, the
alternatives considered, and their consequences. They are referenced throughout the system
documents in [`../system/`](../system/) — the decision table in
[01-executive-summary](../system/01-executive-summary.md) is the master cross-reference.

## Index

| ADR | Title | Status |
|------|-------|--------|
| [ADR-0001](adr-0001-deployment-portability.md) | Deployment portability: portable containers, K8s as reference only | Accepted |
| [ADR-0002](adr-0002-two-tier-topology-with-monolith-mode.md) | Two-tier topology with monolith mode | Accepted |
| [ADR-0003](adr-0003-pluggable-transport-kafka-default.md) | Pluggable transport SPI with Kafka as production default | Accepted |
| [ADR-0004](adr-0004-protobuf-default-wire-format.md) | Protobuf default wire format, JSON negotiable | Accepted |
| [ADR-0005](adr-0005-sharedworker-connection-sharing.md) | SharedWorker-based connection sharing across windows | Accepted |
| [ADR-0006](adr-0006-custom-grid-on-tanstack.md) | Custom grid on TanStack Table + TanStack Virtual | Accepted |
| [ADR-0007](adr-0007-apache-echarts.md) | Apache ECharts behind a thin streaming wrapper | Accepted |
| [ADR-0008](adr-0008-dockview-layout.md) | Dockview for docking layout | Accepted |
| [ADR-0009](adr-0009-unified-datasource-plugin-spi.md) | Unified capability-based data-source plugin SPI | Accepted |
| [ADR-0010](adr-0010-pluggable-repositories-standard-sql.md) | Pluggable repositories on standard SQL; separate audit sink | Accepted |
| [ADR-0011](adr-0011-oidc-keycloak-rbac.md) | OIDC authentication (Keycloak default) with resource-level RBAC | Accepted |
| [ADR-0012](adr-0012-java25-spring-boot4-server-stack.md) | Java 25 + Spring Boot 4 server stack | Accepted |
| [ADR-0013](adr-0013-react-typescript-client-stack.md) | React 19 + TypeScript client stack | Accepted |
| [ADR-0014](adr-0014-keyed-conflation-priority-lanes.md) | Keyed last-value conflation with priority lanes | Accepted |
| [ADR-0015](adr-0015-versioning-and-compatibility.md) | Versioning and compatibility rules | Accepted |
| [ADR-0016](adr-0016-panel-linking-fdc3-channels.md) | Panel linking via FDC3-aligned context channels | Accepted |
| [ADR-0017](adr-0017-hierarchical-design-tokens-user-themes.md) | Hierarchical color design tokens and user-owned themes | Accepted (refined by ADR-0020) |
| [ADR-0018](adr-0018-panels-as-view-layouts.md) | Panels as app-arranged layouts of typed views | Accepted |
| [ADR-0019](adr-0019-actions-framework.md) | Actions as a scoped affordance layer over commands | Accepted (amended 2026-07-16) |
| [ADR-0020](adr-0020-two-tier-editable-semantic-palette.md) | Two-tier-editable semantic color palette (refines ADR-0017) | Proposed |
| [ADR-0021](adr-0021-dynamic-loadability-hot-deployment.md) | Dynamic loadability and hot deployment across all extension surfaces | Proposed |
| [ADR-0022](adr-0022-dialog-presentation-framework.md) | Dialog presentation framework; panel access consolidates on the catalog dialog | Accepted |
| [ADR-0023](adr-0023-settings-item-topbar-pinning.md) | Settings-item topbar pinning (`chrome.topbar.pins`) | Accepted |
| [ADR-0024](adr-0024-oshi-demo-system-source.md) | OSHI for host introspection in the demo-system app (demo-only, isolated) | Accepted |
| [ADR-0025](adr-0025-content-security-policy.md) | Content Security Policy emitted per-request by whoever serves the shell | Accepted |
| [ADR-0026](adr-0026-metadata-asset-refs.md) | Metadata asset refs are same-origin relative paths | Accepted |
| [ADR-0027](adr-0027-sound-override-wiring.md) | Framework-emitted `sound.<eventClass>` settings | Accepted |
| [ADR-0028](adr-0028-panel-settings-menu.md) | Per-panel settings menu over framework-owned panel state | Accepted |
| [ADR-0029](adr-0029-action-controls-pinning-and-servicing.md) | Action controls, pinning and servicing | Accepted |
| [ADR-0030](adr-0030-open-icon-set.md) | The whole Phosphor icon set, generated + lazily chunked | Accepted |
| [ADR-0031](adr-0031-direct-panel-links.md) | Direct panel-to-panel links replace user-facing color channels (amends ADR-0016) | Accepted |
| [ADR-0032](adr-0032-panel-events.md) | Panel events as a non-retained delivery class on the link bus (amends ADR-0016, ADR-0031) | Accepted |
| [ADR-0033](adr-0033-view-parameters-and-record-views.md) | View parameters and record views | Accepted |
| [ADR-0034](adr-0034-value-formatting.md) | Value formatting: ICU patterns, LDML dates, an `intl` escape hatch | Accepted |
| [ADR-0035](adr-0035-parameterised-subscriptions.md) | Parameterised subscriptions and pull-based data sources (§2's `repoint` claim amended by ADR-0039) | Accepted |
| [ADR-0036](adr-0036-plugin-threading-and-embedded-libraries.md) | Plugin threading and embedded libraries (amends ADR-0009) | Proposed |
| [ADR-0037](adr-0037-tck-ships-as-its-own-artifact.md) | The plugin TCK ships as its own artifact, and since #398 the transport suite too (amends ADR-0009) | Accepted |
| [ADR-0038](adr-0038-plugin-context-class-loader.md) | The host installs a plugin's own class loader while plugin code runs (amends ADR-0009) | Accepted |
| [ADR-0039](adr-0039-repoint-is-not-host-driven.md) | `Subscription.repoint` is not host-driven, and the host has nowhere to drive it from (amends ADR-0035) | Accepted |
| [ADR-0040](adr-0040-search-action-replaces-loaded-rows-find.md) | A Search action replaces the loaded-rows find (amends ADR-0028) | Accepted |
| [ADR-0041](adr-0041-ui-font-is-a-standard-property.md) | The UI font is a standard property, not a theme token | Accepted |
| [ADR-0042](adr-0042-column-chooser.md) | The column chooser lists declared columns, and a column may be declared off (amends ADR-0028) | Accepted |
| [ADR-0043](adr-0043-pinned-releases.md) | Pinned releases (0.1.N) to a local registry, with a tested path to GitLab (D10 withdrawn by ADR-0056) | Accepted |
| [ADR-0044](adr-0044-auth-failures-counted-and-audited-per-window.md) | Auth failures counted per refusal and audited per window, not written per attempt | Accepted |
| [ADR-0045](adr-0045-panel-packs-and-metadata-only-panels.md) | Panel packs, and every panel usable from metadata alone (amends ADR-0015, ADR-0021, ADR-0028) | Accepted |
| [ADR-0046](adr-0046-finance-pack-deployed-separately.md) | The finance pack is deployed separately, like any operator pack (amends ADR-0045) | Accepted |
| [ADR-0047](adr-0047-releases-published-locally-for-now.md) | Releases are published locally only, for now (amends ADR-0043) | Accepted |
| [ADR-0048](adr-0048-pack-panel-commands.md) | A pack panel sends commands the application maps for its view; panel contract 2 (amends ADR-0045) | Accepted |
| [ADR-0049](adr-0049-first-run-and-event-log-from-metadata.md) | The first-run layout and the event log come from metadata (amends ADR-0031, ADR-0032) | Accepted |
| [ADR-0050](adr-0050-kept-link-context.md) | A followed panel can keep its context when its links are cut: `onUnlink: keep \| clear` on `resubscribe`, persisted (amends ADR-0016, ADR-0031) | Accepted |
| [ADR-0051](adr-0051-server-build-on-soliscode-parent.md) | The server build inherits soliscode-parent; webui keeps its stricter rules as its own executions, and releases carry the parent POM (amends ADR-0043) | Accepted |
| [ADR-0052](adr-0052-declared-core-view-types.md) | A new core view type may be declared like a pack type (slots, options) and written on the public panel contract; the KPI tile is the first (amends ADR-0045 D2/D4/D5) | Accepted |
| [ADR-0053](adr-0053-audit-source-address.md) | Audit rows record the socket's source address, as the container's forwarded-header policy resolves it; the policy ships off (amends ADR-0044) | Accepted |
| [ADR-0054](adr-0054-markdown-rendering.md) | Markdown from data: markdown-it's token stream built into DOM by an allowlist, no HTML sink; the asset-ref rule moves to the leaf `@soliscode/theme/asset-ref`; a declared core mount may load lazily (amends ADR-0026 §6, ADR-0052 D4) | Accepted |
| [ADR-0055](adr-0055-form-rules-layout-row-editing.md) | Forms: `visibleWhen`/`requiredWhen`/`enabledWhen` on command params, the first two enforced by the server through a Java twin of the action-expression evaluator (`enabledWhen` is presentation); form sections, `onSuccess`, and a form that edits one row (amends forms.md T6, ADR-0019 B5b-2, ADR-0033) | Accepted |
| [ADR-0056](adr-0056-github-and-parent-1-1-0.md) | webui on GitHub and soliscode-parent 1.1.0: every gate runs locally, with no CI workflow (D5, amended), the parent's licence gate in place of webui's allowlist, the Javadoc on GitHub Pages, releases stay alphas (amends ADR-0037, ADR-0043, ADR-0047, ADR-0051) | Accepted |

## Format

Each ADR follows the same structure:

- **Title** — `ADR-NNNN — <decision>`, numbered in the order decisions were taken.
- **Status / Date** — `Proposed`, `Accepted`, `Superseded by ADR-XXXX`, or `Deprecated`,
  with the date of the last status change.
- **Context** — the forces: requirements, constraints, and assumptions driving the decision.
  References SLO ids (`L1`, `C4`, `D1`, `O1`, `R1`, `Q1` from
  [03-nfr-and-slos](../system/03-nfr-and-slos.md)) and assumption ids (`A2`, `A4` from
  [01-executive-summary](../system/01-executive-summary.md)) where relevant.
- **Decision** — what was decided, crisply, in the present tense.
- **Alternatives considered** — each serious alternative and why it was rejected.
- **Consequences** — positive, negative, and follow-up obligations the decision creates.

Conventions: one decision per ADR; ADRs are immutable once Accepted — a change of direction is a
new ADR that supersedes the old one — or, when the original decision still stands and only a part is
revised, a new ADR that **refines** or **amends** it (the earlier ADR keeps its `Accepted` status
with a "refined/amended by ADR-XXXX" note rather than being superseded; e.g. ADR-0020 refines
ADR-0017, and ADR-0031 amends ADR-0016's user-facing model while its context model stands — an
amending ADR strikes the bullets it reverses in place, so a reader landing on the older one is never
told the opposite of what the system does). All
libraries referenced must carry OSI-approved licenses
(assumption A2, NFR Q1); license names are stated where a choice was license-sensitive. The
canonical vocabulary from [../README.md](../README.md) (Client, UI Server, Adapter Server,
Internal Bus, SWP, Record, Table, View, Panel, Workspace, Application Definition) is used
throughout.
